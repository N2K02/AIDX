//! Local episode-fingerprint comparison; no media bytes or I/O.
//! Same rolling Hamming window and first-winner tie rule as SoundPrint.
const MAX: usize = 10_000;
const WINDOW: usize = 48;
fn compare(a: &[i32], b: &[i32], need: usize, max: usize) -> i64 {
    #[cfg(any(target_arch="x86",target_arch="x86_64"))]
    {
        #[cfg(target_arch="x86")] use core::arch::x86::__cpuid;
        #[cfg(target_arch="x86_64")] use core::arch::x86_64::__cpuid;
        // POPCNT is not universal on old x86. Dispatch once, never per word.
        if __cpuid(1).ecx & (1<<23) != 0 {
            // SAFETY: the hardware advertised the instruction above.
            return unsafe { compare_popcnt(a,b,need,max) };
        }
    }
    compare_inner(a,b,need,max)
}
#[cfg(any(target_arch="x86",target_arch="x86_64"))]
#[target_feature(enable="popcnt")]
unsafe fn compare_popcnt(a:&[i32],b:&[i32],need:usize,max:usize)->i64 {
    compare_inner(a,b,need,max)
}
#[inline(always)]
fn compare_inner(a: &[i32], b: &[i32], need: usize, max: usize) -> i64 {
    if a.len() > MAX || b.len() > MAX || need == 0 { return -1; }
    if need > a.len() || need > b.len() { return 0; }
    let mut best = 0usize;
    let mut best_a = 0usize;
    let mut best_b = 0usize;
    let mut wrong = [0u32; WINDOW];
    for shift in -(b.len() as i32 - need as i32)..=(a.len() as i32 - need as i32) {
        let from = shift.max(0) as usize;
        let to = (a.len() as i32).min(b.len() as i32 + shift) as usize;
        if to - from < need.max(best) { continue; }
        let mut sum = 0u32;
        let mut seen = 0usize;
        let mut start = None;
        let mut slot = 0usize;
        for (i, (&x, &y)) in a[from..to].iter().zip(&b[(from as i32 - shift) as usize..(to as i32 - shift) as usize]).enumerate() {
            let w = if x == 0 || y == 0 { 16 } else { (x ^ y).count_ones() };
            if seen >= WINDOW { sum -= wrong[slot]; }
            wrong[slot] = w;
            slot += 1;
            if slot == WINDOW { slot = 0; }
            sum += w;
            seen += 1;
            let at = from + i;
            let alike = seen >= WINDOW && sum <= 537;
            if alike && start.is_none() { start = Some(at + 1 - WINDOW); }
            if let Some(s) = start {
                if !alike || at + 1 == to {
                    let length = at - s - if alike { 0 } else { WINDOW / 4 };
                    if length > best {
                        // Longest-only contract: a longer-than-max winner
                        // can never become an accepted shorter match later.
                        if length > max { return 0; }
                        best = length; best_a = s; best_b = (s as i32 - shift) as usize;
                    }
                    start = None;
                }
            }
        }
    }
    if best < need || best > max { 0 }
    else { 1 + (((best_a as i64) << 28) | ((best_b as i64) << 14) | best as i64) }
}
/// Bounded input slices are read only, no pointers retained. Zero means no
/// match; -1 means invalid. Positive result encodes two starts and length.
/// # Safety
/// Nonnull input arrays must point to the stated readable aligned int32 units.
#[no_mangle]
pub unsafe extern "C" fn aidx_intro_match(a: *const i32, na: usize, b: *const i32, nb: usize,
                                          need: usize, max: usize) -> i64 {
    if na > MAX || nb > MAX || need == 0 || a.is_null() || b.is_null()
        || !a.is_aligned() || !b.is_aligned() { return -1; }
    // SAFETY: JNI owns two bounded private copies for this synchronous call.
    let a = unsafe { core::slice::from_raw_parts(a, na) };
    let b = unsafe { core::slice::from_raw_parts(b, nb) };
    compare(a, b, need, max)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn matched_noise_and_silence() {
        let a = [0x12345678; 500];
        assert_eq!(compare(&a, &a, 187, 500), 1 + 499);
        assert_eq!(compare(&a, &a, 187, 100), 0);
        assert_eq!(compare(&a, &[!0x12345678; 500], 187, 500), 0);
        assert_eq!(compare(&[0; 500], &[0; 500], 187, 500), 0);
        assert_eq!(compare(&[], &a, 187, 500), 0);
    }
    // Slow integer reference of original Kotlin algorithm; includes noisy
    // and shifted matches and verifies the portable and hardware paths.
    fn reference(a:&[i32],b:&[i32],need:i32,max:i32)->i64 {
        let mut best=0; let mut ba=0; let mut bb=0; let mut wrong=[0i32;48];
        for shift in -(b.len() as i32-need)..=a.len() as i32-need {
            let from=0.max(shift);let to=(a.len() as i32).min(b.len() as i32+shift);
            if to-from<need.max(best){continue;}
            let mut sum=0;let mut seen=0usize;let mut start=-1;
            for i in from..to {
                let x=a[i as usize];let y=b[(i-shift) as usize];
                let w=if x==0 || y==0 {16}else{(x^y).count_ones() as i32};
                let slot=seen%48;
                if seen>=48{sum-=wrong[slot];} wrong[slot]=w;sum+=w;seen+=1;
                let alike=seen>=48 && (sum as f32)<48.0*32.0*0.35;
                if alike&&start<0{start=i-48+1;}
                if start>=0&&(!alike||i==to-1){
                    let len=i-start-if alike{0}else{12};
                    if len>best{best=len;ba=start;bb=start-shift;} start=-1;
                }
            }
        }
        if best<need||best>max{0}else{1+(((ba as i64)<<28)|((bb as i64)<<14)|best as i64)}
    }
    #[test] fn randomized_reference_parity(){
        let mut seed=0x3215a9bdu32;
        let mut random=||{seed^=seed<<13;seed^=seed>>17;seed^=seed<<5;seed};
        for k in 0..500 {
            let na=(random()%500+100) as usize;let nb=(random()%500+100) as usize;
            let a:Vec<i32>=(0..na).map(|_|random() as i32).collect();
            let mut b:Vec<i32>=(0..nb).map(|_|random() as i32).collect();
            let n=na.min(nb)-50;
            if k%3==0{b[50..50+n].copy_from_slice(&a[20..20+n]);}
            if k%3==1{for i in 0..n{b[50+i]=a[20+i]^(1<<(random()%32));}}
            let need=random()%100+60;let max=need+random()%500;
            let expected=reference(&a,&b,need as i32,max as i32);
            assert_eq!(compare(&a,&b,need as usize,max as usize),expected,"case {k}");
            assert_eq!(compare_inner(&a,&b,need as usize,max as usize),expected,"portable case {k}");
        }
    }
    #[test] fn invalid_bounds_and_shift() {
        assert_eq!(compare(&[1; MAX + 1], &[1; 100], 80, 100), -1);
        assert_eq!(compare(&[1; 100], &[1; 100], 0, 100), -1);
        let mut a = [0; 600]; let mut b = [0; 600];
        for i in 0..300 {
            let value = ((i as i32).wrapping_mul(0x325ab179)) | 1;
            a[50+i]=value; b[100+i]=value;
        }
        let r=compare(&a,&b,187,500);
        assert!(r>0);
        let p=r-1;
        assert!(((p >> 28) - 50).abs() <= 50);
        assert!((((p >> 14)&0x3fff)-100).abs() <= 50);
    }
}
