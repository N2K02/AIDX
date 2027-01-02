//! Small bounded local metadata/index and playback timing domain. Strings,
//! permissions, media streams and Android lifecycle remain on the caller side.
const MAX:usize=4096;
fn subtitle_hash(size:u64,a:&[u8],b:&[u8])->Option<u64>{
    if size<131_072||a.len()!=65536||b.len()!=65536{return None;}
    let mut sum=size;
    for p in [a,b]{
        for x in p.chunks_exact(8){sum=sum.wrapping_add(u64::from_le_bytes(x.try_into().ok()?));}
    }
    Some(sum)
}
fn subtitle_order(flags:&[i32],downloads:&[i32],out:&mut[i32])->bool{
    let n=flags.len();if n>MAX||downloads.len()!=n||out.len()!=n||flags.iter().any(|&x|!(0..=3).contains(&x)){return false;}
    for(i,x)in out.iter_mut().enumerate(){*x=i as i32;}
    out.sort_unstable_by(|&a,&b|{
        let(a,b)=(a as usize,b as usize);
        (flags[b]&1).cmp(&(flags[a]&1)).then((flags[a]&2).cmp(&(flags[b]&2)))
            .then(downloads[b].cmp(&downloads[a])).then(a.cmp(&b))
    });
    true
}
fn series_next(watched:&[i32],ranks:&[i32])->i32{
    if watched.len()>MAX||watched.len()!=ranks.len()||watched.iter().any(|&x|x!=0&&x!=1)||ranks.iter().any(|&x|x< -1){return -2;}
    let mut best=None::<(usize,i32)>;let mut last=None;
    for(i,&w)in watched.iter().enumerate(){
        if w==1{last=Some(i);continue;}
        let rank=ranks[i];if rank>=0&&best.is_none_or(|(_,old)|rank<old){best=Some((i,rank));}
    }
    if let Some((i,_))=best{return i as i32;}
    let after=last.map_or(0,|i|i+1);
    watched.iter().enumerate().skip(after).find(|&(_,v)|*v==0)
        .or_else(||watched.iter().enumerate().find(|&(_,v)|*v==0)).map_or(-1,|(i,_)|i as i32)
}
/// # Safety
/// Exact 64KiB input slices, aligned writable u64 result.
#[no_mangle]
pub unsafe extern "C" fn aidx_subtitle_hash(size:u64,a:*const u8,b:*const u8,out:*mut u64)->u8{
    if a.is_null()||b.is_null()||out.is_null()||!out.is_aligned(){return 0;}
    match subtitle_hash(size,unsafe{core::slice::from_raw_parts(a,65536)},unsafe{core::slice::from_raw_parts(b,65536)}){
        Some(value)=>{unsafe{*out=value};1},None=>0
    }
}
/// # Safety
/// Aligned nonoverlapping numeric arrays of count elements.
#[no_mangle]
pub unsafe extern "C" fn aidx_subtitle_order(flags:*const i32,downloads:*const i32,count:usize,out:*mut i32)->u8{
    if count>MAX||flags.is_null()||downloads.is_null()||out.is_null()||!flags.is_aligned()||!downloads.is_aligned()||!out.is_aligned(){return 0;}
    subtitle_order(unsafe{core::slice::from_raw_parts(flags,count)},unsafe{core::slice::from_raw_parts(downloads,count)},unsafe{core::slice::from_raw_parts_mut(out,count)}) as u8
}
/// # Safety
/// Aligned numeric input arrays of count elements; no pointers retained.
#[no_mangle]
pub unsafe extern "C" fn aidx_series_next(watched:*const i32,ranks:*const i32,count:usize)->i32{
    if count>MAX||watched.is_null()||ranks.is_null()||!watched.is_aligned()||!ranks.is_aligned(){return -2;}
    series_next(unsafe{core::slice::from_raw_parts(watched,count)},unsafe{core::slice::from_raw_parts(ranks,count)})
}
// Valid nonnegative app times only. -2 means managed fallback.
#[no_mangle]
pub extern "C" fn aidx_playback_rule(op:i32,a:i64,b:i64,c:i64,flags:i32)->i64{
    match op{
        0=>{const STEPS:[i64;10]=[500,2000,4000,8000,15000,30000,30000,30000,60000,60000];
            if a<0{return -2;} if flags&1==0&&a>0{return -1;} STEPS.get(a as usize).copied().unwrap_or(-1)},
        // AB press: 0 mark A, 1 mark B, 2 clear.
        1=>if a<0||b<0||a>i64::MAX-500{-2}else if flags&1==0{0}else if flags&2!=0{2}else if b<a+500{0}else{1},
        // AB jump. -1 is no jump, nonnegative value is A.
        2=>if a<0||b<0||c<0{-2}else if c>=b||c<a-1000{a}else{-1},
        // Sleep timer deadline, expiration and minute reporting.
        3=>if a<0||b<0||b>i32::MAX as i64{-2}else if b==0{-1}else{a.checked_add(b*60000).unwrap_or(-2)},
        4=>if a<0||b<0{-2}else{i64::from(b>=a)},
        5=>if a<0||b<0{-2}else{a.checked_sub(b).and_then(|v|v.checked_add(59999)).map(|v|(v/60000).max(0)).filter(|&v|v<=i32::MAX as i64).unwrap_or(-2)},
        _=>-2
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn checksum_wrap_order_and_next(){
        let a=[255u8;65536];let b=[0u8;65536];
        assert_eq!(subtitle_hash(131072,&a,&b),Some(131072-8192));
        assert_eq!(subtitle_hash(12,&a,&b),None);
        let mut out=[0;5];assert!(subtitle_order(&[0,1,3,1,0],&[8,4,99,4,8],&mut out));assert_eq!(out,[1,3,2,0,4]);
        assert_eq!(series_next(&[0,1,0,0],&[9,-1,2,-1]),2);
        assert_eq!(series_next(&[0,1,0,0],&[-1;4]),2);
        assert_eq!(series_next(&[0,1,1,1],&[-1;4]),0);
        assert_eq!(series_next(&[1,1],&[-1;2]),-1);
        assert_eq!(series_next(&[3],&[-1]),-2);
    }
    #[test]fn timing_bounds(){
        assert_eq!(aidx_playback_rule(0,0,0,0,0),500);
        assert_eq!(aidx_playback_rule(0,1,0,0,0),-1);
        assert_eq!(aidx_playback_rule(1,1000,1500,0,1),1);
        assert_eq!(aidx_playback_rule(1,1000,1499,0,1),0);
        assert_eq!(aidx_playback_rule(2,1000,2000,2000,0),1000);
        assert_eq!(aidx_playback_rule(2,1000,2000,1500,0),-1);
        assert_eq!(aidx_playback_rule(3,1000,2,0,0),121000);
        assert_eq!(aidx_playback_rule(3,i64::MAX,2,0,0),-2);
        assert_eq!(aidx_playback_rule(4,121000,121000,0,0),1);
        assert_eq!(aidx_playback_rule(5,121000,61001,0,0),1);
    }
}
