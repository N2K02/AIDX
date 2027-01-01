//! Bounded streaming UTF-8 validation. No transcoding or allocation: a complete
//! prefix is reported to the JNI adapter; at most three trailing bytes may
//! belong to an incomplete scalar at an input chunk boundary.
const CHUNK_MAX: usize = 32768 + 3;
const ASCII: i32 = 1 << 17;

fn prefix(bytes:&[u8]) -> i32 {
    match core::str::from_utf8(bytes) {
        Ok(_) => bytes.len() as i32,
        Err(e) if e.error_len().is_none() => e.valid_up_to() as i32,
        Err(_) => -1
    }
}

#[no_mangle]
pub unsafe extern "C" fn aidx_utf8_prefix(bytes:*const u8,len:usize) -> i32 {
    if bytes.is_null() || len>CHUNK_MAX {return -1}
    // SAFETY: JNI owns a private, non-aliased stack buffer of the checked
    // length for this synchronous call. No reference escapes.
    let data = unsafe { core::slice::from_raw_parts(bytes,len) };
    if data.is_ascii() { len as i32 | ASCII } else { prefix(data) }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn strict_scalar_validation() {
        for good in ["","English","Σ Français","🧪\0字"] {assert_eq!(prefix(good.as_bytes()),good.len() as i32);}
        for bytes in [&[0xc0,0x80][..],&[0xed,0xa0,0x80][..],&[0xf4,0x90,0x80,0x80][..],&[0x80][..]] {assert_eq!(prefix(bytes),-1);}
        assert_eq!(prefix(&[b'a',0xf0,0x9f,0xa7]),1);
        assert_eq!(prefix(&[0xe0,0x80]),-1);
    }
    #[test] fn ascii_classification_flag() {
        let good=b"ASCII test";
        assert_eq!(unsafe{aidx_utf8_prefix(good.as_ptr(),good.len())},good.len() as i32|ASCII);
        let multibyte="🧪".as_bytes();
        assert_eq!(unsafe{aidx_utf8_prefix(multibyte.as_ptr(),multibyte.len())},multibyte.len() as i32);
    }
    #[test] fn exact_boundary_and_malformed() {
        let mut data=vec![b'A';32767];data.extend_from_slice("🧪".as_bytes());
        for boundary in 32767..=32770 {
            let consumed=prefix(&data[..boundary]) as usize;
            assert_eq!(prefix(&data[consumed..]),(data.len()-consumed) as i32);
        }
        assert_eq!(unsafe {aidx_utf8_prefix(core::ptr::null(),0)},-1);
        assert_eq!(unsafe {aidx_utf8_prefix(data.as_ptr(),CHUNK_MAX+1)},-1);
    }
    #[test] fn arbitrary_input_no_panic_and_prefix_matches_standard() {
        let mut seed=123456u32;
        for length in 0..128 {
            for _ in 0..100 {
                let bytes:Vec<u8>=(0..length).map(|_|{seed=seed.wrapping_mul(1664525).wrapping_add(1013904223);(seed>>24) as u8}).collect();
                let r=prefix(&bytes);
                if r>=0 {
                    assert!(core::str::from_utf8(&bytes[..r as usize]).is_ok());
                    assert!(bytes.len()-r as usize <=3);
                }
            }
        }
    }
}
