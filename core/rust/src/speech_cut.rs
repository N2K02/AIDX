//! Find a quiet speech-block boundary using a checked, bounded sliding energy sum.
//! 16 kHz PCM, at most the app's existing 24-second recognition block.
const STEP: usize=3200;
const HOP: usize=STEP/2;
const MAX: usize=24*16000;
fn energy(v:f32)->Option<f64> { if v.is_finite() { Some((v as f64)*(v as f64)) } else {None} }
fn cut(pcm:&[f32])->usize {
    let n=pcm.len();
    if n<STEP*6{return n;}
    let mut at=n*2/3;
    if at+STEP>n{return n;}
    let mut sum=0f64;let mut bad=0usize;
    for &v in &pcm[at..at+STEP] {match energy(v){Some(e)=>sum+=e,None=>bad+=1}}
    let mut quiet=f64::MAX;let mut best=n;
    loop {
        if bad==0 && sum.max(0.0)<=quiet {quiet=sum.max(0.0);best=at+HOP;}
        let next=at+HOP;
        if next+STEP>n {break;}
        for &v in &pcm[at..next] {match energy(v){Some(e)=>sum-=e,None=>bad-=1}}
        for &v in &pcm[at+STEP..next+STEP] {match energy(v){Some(e)=>sum+=e,None=>bad+=1}}
        at=next;
    }
    best
}
/// C caller provides a read-only, aligned PCM range; no pointer is retained.
#[no_mangle]
pub unsafe extern "C" fn aidx_speech_cut(data:*const f32,count:usize)->i32 {
    if count>MAX || (count>0&&(data.is_null()||!data.is_aligned())) { return -1; }
    if count==0{return 0;}
    // SAFETY: JNI caller bounds the valid read range and keeps it pinned.
    cut(unsafe{core::slice::from_raw_parts(data,count)}) as i32
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn sliding_cut_finds_pause_and_is_bounded() {
        let mut pcm=vec![0.5;MAX];
        pcm[16*16000..17*16000].fill(0.0);
        assert!((16*16000..=17*16000).contains(&cut(&pcm)));
        assert_eq!(cut(&pcm[..1000]),1000);
        assert_eq!(unsafe{aidx_speech_cut(core::ptr::null(),1)},-1);
        assert_eq!(unsafe{aidx_speech_cut(pcm.as_ptr(),MAX+1)},-1);
    }
    #[test] fn invalid_windows_do_not_look_like_silence() {
        let mut pcm=vec![f32::NAN;MAX];
        assert_eq!(cut(&pcm),MAX);
        pcm[300000..320000].fill(0.);
        assert!((300000..320000).contains(&cut(&pcm)));
    }
}
