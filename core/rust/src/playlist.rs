//! UTF-16 M3U structural index. No media access or address interpretation.
const MAX_TEXT: usize = 8_000_000;
const MAX_ROWS: usize = 100_000;
fn whitespace(c: u16) -> bool {
    matches!(c, 9..=13 | 0x1c..=0x20 | 0xa0 | 0x1680 | 0x2000..=0x200a | 0x2028..=0x2029 | 0x202f | 0x205f | 0x3000)
}
fn prefix(line: &[u16], tag: &[u8]) -> bool {
    line.len() >= tag.len() && line.iter().zip(tag).all(|(&c,&t)| c == u16::from(t) || c == u16::from(t.to_ascii_lowercase()) || (t==b'I' && matches!(c,0x130|0x131)))
}
fn scan(input: &[u16], output: &mut [i32]) -> Option<usize> {
    let mut start = usize::from(input.first()==Some(&0xfeff));
    let mut count=0;
    while start<input.len() {
        let mut end=start;
        while end<input.len() && !matches!(input[end],10|13) {end+=1;}
        let mut a=start; let mut b=end;
        while a<b && whitespace(input[a]) {a+=1;}
        while b>a && whitespace(input[b-1]) {b-=1;}
        let line=&input[a..b];
        let kind=match line.first() {
            None=>0,
            Some(35)=>if prefix(line,b"#EXTINF:"){1} else if prefix(line,b"#EXTVLCOPT:"){2}
                else if prefix(line,b"#EXTGRP:"){3} else {0},
            Some(_)=>4,
        };
        if kind!=0 {
            if count>=MAX_ROWS {return None;}
            // The first JNI call only counts rows. Quote/comma offsets
            // are needed exclusively when writing the structural index.
            if !output.is_empty() {
                let mut comma=-1;
                if kind==1 {
                    let mut quoted=false;
                    for (i,&c) in line[8..].iter().enumerate() {
                        if c==34 {quoted=!quoted;} else if c==44 && !quoted {comma=i as i32;break;}
                    }
                }
                output.get_mut(count*4..count*4+4)?.copy_from_slice(&[a as i32,b as i32,kind,comma]);
            }
            count+=1;
        }
        start=end+1;
        if input.get(end)==Some(&13) && input.get(start)==Some(&10) {start+=1;}
    }
    Some(count*4)
}
// SAFETY: JNI owns immutable input and distinct writable output; both are
// bounded before slice construction. Null output requests the required size.
#[no_mangle]
pub unsafe extern "C" fn aidx_playlist_index(input:*const u16,len:usize,out:*mut i32,cap:usize)->i32 {
    if input.is_null()||len>MAX_TEXT||cap>MAX_ROWS*4|| (out.is_null()&&cap!=0) {return -1;}
    let input=unsafe {core::slice::from_raw_parts(input,len)};
    let result=if cap==0 {scan(input,&mut [])} else {scan(input,unsafe{core::slice::from_raw_parts_mut(out,cap)})};
    result.map_or(-1,|n|n as i32)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn unicode_crlf_quotes_and_tags() {
        let input:Vec<_>="\u{feff}#EXTM3U\r\n \u{a0}#extınf:-1 group-title=\"a,b\", title \r#EXTGRP: News\n#comment\n https://example.test \n".encode_utf16().collect();
        let mut output=[0;20];
        assert_eq!(scan(&input,&mut output),Some(12));
        assert_eq!(output[2],1); assert_eq!(output[3],20);
        assert_eq!(output[6],3); assert_eq!(output[10],4);
        assert_eq!(scan(&input,&mut []),Some(12));
        assert_eq!(scan(&input,&mut [0;4]),None);
    }
    // Prior scanner retained as an independent structural reference.
    fn reference_scan(input: &[u16], output: &mut [i32]) -> Option<usize> {
        let mut start = usize::from(input.first()==Some(&0xfeff));
        let mut count=0;
        while start<input.len() {
            let mut end=start;
            while end<input.len() && !matches!(input[end],10|13) {end+=1;}
            let mut a=start; let mut b=end;
            while a<b && whitespace(input[a]) {a+=1;}
            while b>a && whitespace(input[b-1]) {b-=1;}
            let line=&input[a..b];
            let kind=if prefix(line,b"#EXTINF:"){1} else if prefix(line,b"#EXTVLCOPT:"){2}
                else if prefix(line,b"#EXTGRP:"){3} else if !line.is_empty() && line[0]!=35 {4} else {0};
            if kind!=0 {
                if count>=MAX_ROWS {return None;}
                let mut comma=-1;
                if kind==1 {
                    let mut quoted=false;
                    for (i,&c) in line[8..].iter().enumerate() {
                        if c==34 {quoted=!quoted;} else if c==44 && !quoted {comma=i as i32;break;}
                    }
                }
                if !output.is_empty() {
                    output.get_mut(count*4..count*4+4)?.copy_from_slice(&[a as i32,b as i32,kind,comma]);
                }
                count+=1;
            }
            start=end+1;
            if input.get(end)==Some(&13) && input.get(start)==Some(&10) {start+=1;}
        }
        Some(count*4)
    }
    #[test] fn sizing_and_index_match_previous_parser(){
        let lines=["#EXTINF:-1 group-title=\"a,b\", title", "#extınf:0,\"x", "#EXTVLCOPT:x",
            "#extgrp: x", "#comment", "https://example.test", "", " \t", "#EXTINF:",
            " #EXTINF:0,\u{a0}", "x\u{2000}", "#EXTINF:0,\"a,b\"", "#EXTİNf:0,\"q\""];
        let mut seed=73u64;
        for case in 0..512 {
            let mut input=Vec::new();
            if case%2==0 {input.push(0xfeff);}
            for i in 0..case%65 {
                seed=seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                input.extend(lines[(seed as usize)%lines.len()].encode_utf16());
                if i%7==0 {input.push(0xd800);}
                match (seed>>32)%4 {0=>input.push(10),1=>input.push(13),
                    2=>input.extend([13,10]),_=>{}}
            }
            let size=reference_scan(&input,&mut []);
            assert_eq!(scan(&input,&mut []),size);
            let mut actual=vec![-777;size.unwrap()+4];
            let mut expected=actual.clone();
            assert_eq!(scan(&input,&mut actual),reference_scan(&input,&mut expected));
            assert_eq!(actual,expected,"case {case}");
            if size.unwrap()>4 {
                let cap=size.unwrap()-1;
                assert_eq!(scan(&input,&mut actual[..cap]),reference_scan(&input,&mut expected[..cap]));
                assert_eq!(actual,expected);
            }
        }
        let oversized=vec![65,10].repeat(MAX_ROWS+1);
        assert_eq!(scan(&oversized,&mut []),None);
        let exact=vec![65,10].repeat(MAX_ROWS);
        assert_eq!(scan(&exact,&mut []),Some(MAX_ROWS*4));
    }
    #[test] fn bounded_and_malformed_utf16() {
        let input=[0xd800,10,35,0xdfff,13,65];
        let mut out=[0;8]; assert_eq!(scan(&input,&mut out),Some(8));
        assert_eq!(out,[0,1,4,-1,5,6,4,-1]);
        let input=vec![65,10].repeat(MAX_ROWS+1);
        assert_eq!(scan(&input,&mut []),None);
    }
}
