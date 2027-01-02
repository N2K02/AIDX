//! Bounded portable online-regression update. No allocation or retained pointer.
const MAX: usize = 8;
const LIMIT: f64 = 1_000_000.0;

fn valid_num(v: f32) -> bool { v.is_finite() && (v as f64).abs() <= LIMIT }

/// Return a complete candidate state only after checking every intermediate.
/// Input covariance is symmetric and bounded; loaded covariance is separately
/// checked for PSD by the owning Kotlin state parser.
pub fn update(w: &[f32], p: &[f32], x: &[f32], y: f32, noise: f32, drift: f32, out: &mut [f32]) -> bool {
    let n = w.len();
    if !(1..=MAX).contains(&n) || p.len() != n*n || x.len() != n || out.len() != n+n*n ||
        !valid_num(y) || !noise.is_finite() || noise < 1e-9 || noise > 10.0 ||
        !drift.is_finite() || !(0.0..=1.0).contains(&drift) ||
        w.iter().chain(x).any(|v| !valid_num(*v)) ||
        p.iter().any(|v| !v.is_finite() || v.abs() > 10.0) {
        return false;
    }
    for i in 0..n {
        if p[i*n+i] < 0.0 { return false; }
        for j in 0..i { if (p[i*n+j]-p[j*n+i]).abs() > 1e-5 { return false; } }
    }
    let mut px = [0f64; MAX];
    let mut prediction = 0f64;
    for i in 0..n {
        prediction += w[i] as f64 * x[i] as f64;
        for j in 0..n { px[i] += p[i*n+j] as f64 * x[j] as f64; }
    }
    let mut variance = noise as f64;
    for i in 0..n { variance += x[i] as f64 * px[i]; }
    if !variance.is_finite() || variance < noise as f64 * 0.5 { return false; }
    let error = y as f64 - prediction;
    let mut candidate = [0f32; MAX + MAX*MAX];
    for i in 0..n {
        let next = w[i] as f64 + px[i]/variance*error;
        if !next.is_finite() || next.abs() > LIMIT { return false; }
        candidate[i] = next as f32;
        for j in 0..=i {
            let mut cov = (p[i*n+j] as f64 + p[j*n+i] as f64) * 0.5 - px[i]*px[j]/variance;
            if i == j { cov = (cov + drift as f64).clamp(1e-6, 10.0); }
            if !cov.is_finite() || cov.abs() > 10.0 { return false; }
            let value = cov as f32;
            candidate[n+i*n+j] = value;
            candidate[n+j*n+i] = value;
        }
    }
    out.copy_from_slice(&candidate[..out.len()]);
    true
}

/// JNI bridge provides disjoint, aligned buffers with exact checked lengths.
#[no_mangle]
pub unsafe extern "C" fn aidx_learner_update(w: *const f32, p: *const f32, x: *const f32,
    n: usize, y: f32, noise: f32, drift: f32, result: *mut f32) -> u8 {
    if !(1..=MAX).contains(&n) || [w,p,x,result as *const f32].iter().any(|v| v.is_null() || !v.is_aligned()) {
        return 0;
    }
    // SAFETY: caller checks dimensions, provides disjoint fixed stack arrays.
    let (w,p,x,out) = unsafe { (core::slice::from_raw_parts(w,n),
        core::slice::from_raw_parts(p,n*n), core::slice::from_raw_parts(x,n),
        core::slice::from_raw_parts_mut(result,n+n*n)) };
    update(w,p,x,y,noise,drift,out) as u8
}

#[cfg(test)]
mod tests {
    use super::*;
    fn previous_update(w: &[f32], p: &[f32], x: &[f32], y: f32, noise: f32, drift: f32, out: &mut [f32]) -> bool {
        let n = w.len();
        if !(1..=MAX).contains(&n) || p.len() != n*n || x.len() != n || out.len() != n+n*n ||
            !valid_num(y) || !noise.is_finite() || noise < 1e-9 || noise > 10.0 ||
            !drift.is_finite() || !(0.0..=1.0).contains(&drift) ||
            w.iter().chain(x).any(|v| !valid_num(*v)) ||
            p.iter().any(|v| !v.is_finite() || v.abs() > 10.0) {
            return false;
        }
        for i in 0..n {
            if p[i*n+i] < 0.0 { return false; }
            for j in 0..i { if (p[i*n+j]-p[j*n+i]).abs() > 1e-5 { return false; } }
        }
        let mut px = [0f64; MAX];
        let mut prediction = 0f64;
        for i in 0..n {
            prediction += w[i] as f64 * x[i] as f64;
            for j in 0..n { px[i] += p[i*n+j] as f64 * x[j] as f64; }
        }
        let mut variance = noise as f64;
        for i in 0..n { variance += x[i] as f64 * px[i]; }
        if !variance.is_finite() || variance < noise as f64 * 0.5 { return false; }
        let error = y as f64 - prediction;
        let mut candidate = [0f32; MAX + MAX*MAX];
        for i in 0..n {
            let next = w[i] as f64 + px[i]/variance*error;
            if !next.is_finite() || next.abs() > LIMIT { return false; }
            candidate[i] = next as f32;
            for j in 0..n {
                let mut cov = (p[i*n+j] as f64 + p[j*n+i] as f64) * 0.5 - px[i]*px[j]/variance;
                if i == j { cov = (cov + drift as f64).clamp(1e-6, 10.0); }
                if !cov.is_finite() || cov.abs() > 10.0 { return false; }
                candidate[n+i*n+j] = cov as f32;
            }
        }
        out.copy_from_slice(&candidate[..out.len()]);
        true
    }

    #[test]
    fn triangular_covariance_matches_full_reference() {
        let mut seed = 19u64;
        for n in 1..=MAX {
            for case in 0..128 {
                let mut sample = || {
                    seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                    ((seed >> 32) as i32 % 1024) as f32 / 1024.0
                };
                let w: Vec<f32> = (0..n).map(|_| sample()).collect();
                let x: Vec<f32> = (0..n).map(|_| sample()).collect();
                let mut p = vec![0.0; n*n];
                for i in 0..n {
                    p[i*n+i] = 1.0;
                    for j in 0..i {
                        let v = sample() * 0.01;
                        p[i*n+j] = v;
                        p[j*n+i] = v + if case % 2 == 0 { 0.000001 } else { 0.0 };
                    }
                }
                if case % 17 == 0 { p[0] = -1.0; }
                let mut actual = vec![42.0; n+n*n];
                let mut expected = actual.clone();
                let y = sample();
                let a = update(&w, &p, &x, y, 0.02, 0.0001, &mut actual);
                let b = previous_update(&w, &p, &x, y, 0.02, 0.0001, &mut expected);
                assert_eq!(a, b);
                assert!(actual.iter().zip(&expected).all(|(a,b)| a.to_bits() == b.to_bits()));
            }
        }
    }
    #[test] fn exact_small_reference_and_symmetry() {
        let mut out=[0.;6];
        assert!(update(&[0.3,1.5], &[1.,0.,0.,1.], &[1.,2.], 2.0,0.02,0.0001,&mut out));
        let expected=[0.041035857,0.9820717,0.8008968,-0.3984064,-0.3984064,0.2032872];
        for (a,b) in out.iter().zip(expected) { assert!((a-b).abs()<1e-5, "{a} {b}"); }
    }
    #[test] fn malformed_input_does_not_mutate_output() {
        let mut out=[42.;6];
        for x in [&[1.][..],&[1.,f32::NAN],&[1.,f32::INFINITY],&[1.,1e9]] {
            assert!(!update(&[0.,0.],&[1.,0.,0.,1.],x,1.,0.02,0.0,&mut out));
            assert_eq!(out,[42.;6]);
        }
        assert!(!update(&[0.,0.],&[1.,9.,9.,1.],&[1.,-1.],1.,0.02,0.0,&mut out));
        assert_eq!(out,[42.;6]);
    }
    #[test] fn repeated_bounded_measurements_learn_without_nonfinite_state() {
        let mut w=[0.3,1.5];let mut p=[1.,0.,0.,1.];let mut out=[0.;6];
        for i in 0..2000 {
            let x=(i%17) as f32/10.0;
            assert!(update(&w,&p,&[1.,x],0.4+0.8*x,0.02,0.0001,&mut out));
            w.copy_from_slice(&out[..2]);p.copy_from_slice(&out[2..]);
        }
        assert!((w[0]-0.4).abs()<0.03 && (w[1]-0.8).abs()<0.03);
        assert_eq!(p[1],p[2]);
    }
}
