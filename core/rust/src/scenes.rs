//! Bounded numeric scene inference from app-provided small RGB frame samples.
//! No media loading, decoding, protected content access, or retained storage.
const FEATURES: usize=70;
const MAX_PIXELS: usize=65536;
const MAX_FRAMES: usize=1024;
const MOST: usize=24;
fn describe(px:&[i32],w:usize,h:usize,out:&mut[f32;FEATURES])->bool{
    if w==0||h==0||w.checked_mul(h)!=Some(px.len())||px.len()>MAX_PIXELS{return false;}
    out.fill(0.0);
    let mut areas=[0u32;6];
    let unit=1.0f32/(px.len() as f32);
    // Exact ceil boundaries of floor(x*3/w), including widths 1 and 2.
    // Process each row in original pixel order; no division per pixel.
    let first=w.div_ceil(3);
    let second=(2*w).div_ceil(3);
    for (y,row) in px.chunks_exact(w).enumerate() {
        let base=y*2/h*3;
        for (column,band) in [&row[..first],&row[first..second],&row[second..]].into_iter().enumerate(){
            let a=base+column;
            for &pixel in band {
                let p=pixel as u32;
                let r=(p>>16)&255;let g=(p>>8)&255;let b=p&255;
                out[((r>>6)*16+(g>>6)*4+(b>>6)) as usize]+=unit;
                out[64+a]+=(r as f32*0.21+g as f32*0.72+b as f32*0.07)/255.0;
            }
            areas[a]+=band.len() as u32;
        }
    }
    for a in 0..6{out[64+a]=out[64+a]/areas[a].max(1) as f32*0.5;}
    true
}
fn mean(samples:&[f32],from:usize,to:usize,out:&mut[f32;FEATURES]){
    out.fill(0.0);
    let count=(to-from) as f32;
    for row in samples[from*FEATURES..to*FEATURES].chunks_exact(FEATURES){
        for (o,&v) in out.iter_mut().zip(row){*o+=v/count;}
    }
}
fn root(value:f64)->f64{
    #[cfg(test)]{value.sqrt()}
    #[cfg(not(test))]{
        extern "C"{fn sqrt(value:f64)->f64;}
        // SAFETY: libm scalar; value is nonnegative and finite.
        unsafe{sqrt(value)}
    }
}
fn starts(times:&[i64],samples:&[f32],duration:i64,out:&mut[i64;MOST])->Option<usize>{
    let n=times.len();
    if n>MAX_FRAMES||samples.len()!=n*FEATURES||duration<0
       ||times.iter().any(|&t|t<0||t>duration)||times.windows(2).any(|p|p[0]>p[1])
       ||samples.iter().any(|v|!v.is_finite()||*v<0.0||*v>2.0){return None;}
    if n<12{return Some(0);}
    let mut change=[0f32;MAX_FRAMES];
    let mut before=[0f32;FEATURES]; let mut after=[0f32;FEATURES];
    for i in 2..n-1{
        mean(samples,i.saturating_sub(5),i,&mut before);
        mean(samples,i,(i+5).min(n),&mut after);
        let mut d=0.0f32; let mut here=0.0f32;
        for k in 0..FEATURES{d+=(before[k]-after[k]).abs();}
        for k in 0..FEATURES{here+=(samples[i*FEATURES+k]-samples[(i-1)*FEATURES+k]).abs();}
        change[i]=d+0.5*here;
    }
    // Match Kotlin FloatArray.average(): accumulate in double, then round.
    let usual=(change[..n].iter().map(|&v|v as f64).sum::<f64>()/n as f64) as f32;
    let variance=change[..n].iter().map(|&v|{let d=v-usual;(d*d) as f64}).sum::<f64>()/n as f64;
    let spread=root(variance) as f32;
    let gap=75_000i64.max(duration/30).min(duration/4);
    let mut order=[0usize;MAX_FRAMES];
    for (i,o) in order[..n].iter_mut().enumerate(){*o=i;}
    // Stable tie rule of Kotlin's sortedByDescending: earlier index first.
    order[..n].sort_unstable_by(|&a,&b|change[b].total_cmp(&change[a]).then(a.cmp(&b)));
    let mut used=1;
    out[0]=0;
    for &i in &order[..n]{
        if used>=MOST||change[i]<usual+0.6*spread||change[i]<0.25{break;}
        let at=times[i];
        if at>=gap&&duration-at>=gap/2&&out[1..used].iter().all(|&prior|(prior-at).abs()>=gap){
            out[used]=at;used+=1;
        }
    }
    if used==1{return Some(0);}
    out[1..used].sort_unstable();
    Some(used)
}
/// # Safety
/// Aligned nonoverlapping buffers of stated lengths; caller owns lifetimes.
#[no_mangle]
pub unsafe extern "C" fn aidx_scene_describe(px:*const i32,n:usize,w:usize,h:usize,out:*mut f32)->u8{
    if n>MAX_PIXELS||px.is_null()||out.is_null()||!px.is_aligned()||!out.is_aligned(){return 0;}
    let input=unsafe{core::slice::from_raw_parts(px,n)};
    let mut result=[0.0;FEATURES];
    if !describe(input,w,h,&mut result){return 0;}
    unsafe{core::ptr::copy_nonoverlapping(result.as_ptr(),out,FEATURES)};
    1
}
/// # Safety
/// Aligned nonoverlapping times, n*70 feature values and 24-long output.
#[no_mangle]
pub unsafe extern "C" fn aidx_scene_starts(times:*const i64,samples:*const f32,n:usize,duration:i64,out:*mut i64)->i32{
    if n>MAX_FRAMES||times.is_null()||samples.is_null()||out.is_null()||!times.is_aligned()||!samples.is_aligned()||!out.is_aligned(){return -1;}
    let times=unsafe{core::slice::from_raw_parts(times,n)};
    let samples=unsafe{core::slice::from_raw_parts(samples,n*FEATURES)};
    let mut result=[0i64;MOST];
    let Some(used)=starts(times,samples,duration,&mut result)else{return -1;};
    unsafe{core::ptr::copy_nonoverlapping(result.as_ptr(),out,used)};
    used as i32
}
#[cfg(test)]
mod tests{
    use super::*;
    fn descriptor_reference(px:&[i32],w:usize,h:usize)->[f32;FEATURES]{
        let mut out=[0.0;FEATURES];
        let mut areas=[0u32;6];
        let unit=1.0f32/(px.len() as f32);
    for y in 0..h {
        for x in 0..w{
            let p=px[y*w+x] as u32;
            let r=(p>>16)&255;let g=(p>>8)&255;let b=p&255;
            out[((r>>6)*16+(g>>6)*4+(b>>6)) as usize]+=unit;
            let a=y*2/h*3+x*3/w;
            out[64+a]+=(r as f32*0.21+g as f32*0.72+b as f32*0.07)/255.0;
            areas[a]+=1;
        }
    }
        for a in 0..6{out[64+a]=out[64+a]/areas[a].max(1) as f32*0.5;}
        out
    }
    #[test]fn descriptor_bands_preserve_exact_pixel_accumulation(){
        let mut seed=17u32;
        let mut dimensions=Vec::new();
        for w in 1..=17 {for h in 1..=17 {dimensions.push((w,h));}}
        dimensions.extend([(1,MAX_PIXELS),(MAX_PIXELS,1),(256,256),(255,257)]);
        for (w,h) in dimensions {
            let px:Vec<i32>=(0..w*h).map(|_|{
                seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);
                seed as i32
            }).collect();
            let expected=descriptor_reference(&px,w,h);
            let mut actual=[0.0;FEATURES];
            assert!(describe(&px,w,h,&mut actual));
            assert_eq!(actual.map(f32::to_bits),expected.map(f32::to_bits),"dimensions {w}x{h}");
        }
    }
    #[test]fn descriptor_and_bounds(){
        let mut out=[0.0;FEATURES];
        assert!(describe(&[0xff0000;6],3,2,&mut out));
        assert!((out[48]-1.0).abs()<1e-6);
        assert!((out[64]-0.105).abs()<1e-6);
        assert!(!describe(&[0;2],3,2,&mut out));
        assert!(!describe(&[0;2],usize::MAX,2,&mut out));
    }
    #[test]fn stable_scene_picking(){
        let times:Vec<_>=(0..240).map(|i|i*5000).collect();
        let mut sample=vec![0.0;times.len()*FEATURES];
        for (i,row) in sample.chunks_exact_mut(FEATURES).enumerate(){row[(i/60)%4]=1.0;}
        let mut out=[0;MOST];
        assert_eq!(starts(&times,&sample,1_200_000,&mut out),Some(4));
        assert_eq!(&out[..4],&[0,300000,600000,900000]);
        sample.fill(0.0);assert_eq!(starts(&times,&sample,1_200_000,&mut out),Some(0));
        sample[0]=f32::NAN;assert_eq!(starts(&times,&sample,1_200_000,&mut out),None);
        assert_eq!(starts(&times,&sample[..1],1_200_000,&mut out),None);
    }
}
