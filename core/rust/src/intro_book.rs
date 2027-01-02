//! Local intro-book lookup over bounded UTF-16 records. Keep Kotlin's first
//! well-shaped matching row, sign/overflow checks, CR/LF and exact unit keys.
const BOOK_LIMIT: usize = 131072;
const KEY_LIMIT: usize = 4096;

fn number(s: &[u16]) -> Result<Option<i64>, ()> {
    // Java Character.digit can accept non-ASCII digits. Delegate those cases
    // to the original Kotlin decoder rather than approximate Unicode rules.
    if s.iter().any(|&c| c > 127) { return Err(()); }
    let (negative, digits) = match s.first() {
        Some(45) => (true, &s[1..]),
        Some(43) => (false, &s[1..]),
        _ => (false, s),
    };
    if digits.is_empty() { return Ok(None); }
    let max = i64::MAX as u64 + u64::from(negative);
    let mut value = 0u64;
    for &c in digits {
        if !(48..=57).contains(&c) { return Ok(None); }
        let Some(next) = value.checked_mul(10).and_then(|v| v.checked_add(u64::from(c - 48))) else {
            return Ok(None);
        };
        if next > max { return Ok(None); }
        value = next;
    }
    if negative && value == (1u64 << 63) { Ok(Some(i64::MIN)) }
    else if negative { Ok(Some(-(value as i64))) }
    else { Ok(Some(value as i64)) }
}

fn lookup(book: &[u16], key: &[u16]) -> Result<Option<[i64; 2]>, ()> {
    if book.len() > BOOK_LIMIT || key.len() > KEY_LIMIT { return Err(()); }
    // CRLF generates an extra empty line; it cannot have 3 tab fields.
    for line in book.split(|&unit| unit == 13 || unit == 10) {
        let mut fields = line.split(|&unit| unit == 9);
        if fields.next() != Some(key) { continue; }
        let (Some(a), Some(b), None) = (fields.next(), fields.next(), fields.next()) else { continue; };
        // The first matching three-field row wins even if either number
        // is malformed; later rows with the same key must not take over.
        return Ok(match (number(a)?, number(b)?) {
            (Some(a), Some(b)) => Some([a, b]),
            _ => None,
        });
    }
    Ok(None)
}

/// # Safety
/// Both UTF-16 spans are readable/aligned for the duration of the call; output
/// is a disjoint, writable, aligned pair. JNI owns all buffers.
#[no_mangle]
pub unsafe extern "C" fn aidx_intro_book_find(
    book: *const u16, len: usize, key: *const u16, key_len: usize, output: *mut i64,
) -> i32 {
    if len > BOOK_LIMIT || key_len > KEY_LIMIT || book.is_null() || key.is_null()
        || !book.is_aligned() || !key.is_aligned() || output.is_null() || !output.is_aligned() {
        return -2;
    }
    let book = unsafe { core::slice::from_raw_parts(book, len) };
    let key = unsafe { core::slice::from_raw_parts(key, key_len) };
    match lookup(book, key) {
        Ok(Some([a,b])) => { unsafe { output.write(a); output.add(1).write(b); } 1 },
        Ok(None) => 0,
        Err(()) => -2,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn read(book: &str, key: &str) -> Result<Option<[i64;2]>,()> {
        lookup(&book.encode_utf16().collect::<Vec<_>>(),&key.encode_utf16().collect::<Vec<_>>())
    }
    #[test]
    fn exact_first_well_shaped_row_and_separators() {
        assert_eq!(read("k\t1\t2\t3\r\nk\t-2\t+9\rk\t4\t5", "k"), Ok(Some([-2,9])));
        assert_eq!(read("k\tbad\t2\nk\t4\t5", "k"), Ok(None));
        assert_eq!(read("é\t0\t-1\nÉ\t8\t9", "é"), Ok(Some([0,-1])));
        assert_eq!(read("\t8\t9", ""), Ok(Some([8,9])));
        assert_eq!(read("k\t8\t9", "K"), Ok(None));
        assert_eq!(lookup(&[0xd800,9,49,9,50], &[0xd800]), Ok(Some([1,2])));
    }
    #[test]
    fn signed_bounds_and_unicode_fallback() {
        assert_eq!(read("k\t-9223372036854775808\t9223372036854775807", "k"), Ok(Some([i64::MIN,i64::MAX])));
        for n in ["9223372036854775808","-9223372036854775809","--1"," 1","1 ","","+"] {
            assert_eq!(read(&format!("k\t{n}\t0"),"k"), Ok(None));
        }
        assert_eq!(read("k\t-0\t+0003", "k"), Ok(Some([0,3])));
        assert_eq!(read("k\t١\t2", "k"), Err(()));
    }
    #[test]
    fn ffi_bounds_and_no_write_on_failure() {
        let mut out=[71,72];
        let book=[107,9,49,9,50];let key=[107];
        unsafe {
            assert_eq!(aidx_intro_book_find(book.as_ptr(),book.len(),key.as_ptr(),1,out.as_mut_ptr()),1);
            assert_eq!(out,[1,2]);
            assert_eq!(aidx_intro_book_find(book.as_ptr(),BOOK_LIMIT+1,key.as_ptr(),1,out.as_mut_ptr()),-2);
            assert_eq!(out,[1,2]);
            assert_eq!(aidx_intro_book_find(book.as_ptr(),book.len(),[108].as_ptr(),1,out.as_mut_ptr()),0);
            assert_eq!(out,[1,2]);
        }
    }
}
