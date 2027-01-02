//! Checked, allocation-free H.264/H.265 NAL framing and RBSP unescape.
//!
//! The C++ decoder owns each input and output buffer; Rust owns all scanning,
//! encoded-length calculation and emulation-prevention byte removal. The FFI
//! preserves existing permissive damaged-stream handling. Codec headers, pixel
//! reconstruction and hardware fallback remain in their existing engines.
#![deny(unsafe_op_in_unsafe_fn)]
#![cfg_attr(not(test), no_std)]

mod learner;
mod speech_cut;
mod intro;
mod intro_book;
mod utf8;
mod playlist;
mod scenes;
mod media_domain;

#[cfg(not(test))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo<'_>) -> ! {
    extern "C" { fn abort() -> !; }
    // SAFETY: libc abort is a non-returning process termination function;
    // panic cannot unwind across C++.
    unsafe { abort() }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(C)]
pub struct NalRange {
    pub offset: usize,
    pub length: usize,
    pub next: usize,
}

fn marker(input: &[u8], offset: usize, last: u8) -> Option<usize> {
    // A 00 00 xx marker must end with xx. Quickly reject eight-byte blocks
    // that contain no matching final byte; only then examine byte positions.
    // The zero-byte test may over-report matches, so the exact slice test
    // below always decides. Safe arrays preserve the bounds and alignment
    // on every architecture; the final two zero bytes may cross a block.
    const ONES: u64 = 0x0101_0101_0101_0101;
    const HIGH: u64 = 0x8080_8080_8080_8080;
    let from = offset.checked_add(2)?;
    let (blocks, tail) = input.get(from..)?.as_chunks::<8>();
    let repeated = u64::from_ne_bytes([last; 8]);
    let exact = |end: usize, byte: u8| {
        byte == last && input.get(end - 2..end) == Some(&[0, 0])
    };
    for (block_index, block) in blocks.iter().enumerate() {
        let different = u64::from_ne_bytes(*block) ^ repeated;
        if (different.wrapping_sub(ONES) & !different & HIGH) == 0 {
            continue;
        }
        // Both positions are within input: as_chunks provides complete
        // arrays and our starting position is at least two.
        let at = from + block_index * 8;
        for (i, &byte) in block.iter().enumerate() {
            if exact(at + i, byte) { return Some(at + i - 2); }
        }
    }
    let at = from + blocks.len() * 8;
    for (i, &byte) in tail.iter().enumerate() {
        if exact(at + i, byte) { return Some(at + i - 2); }
    }
    None
}

fn next_annex_b(input: &[u8], offset: usize, trim_zeros: bool) -> Option<NalRange> {
    let begin = marker(input, offset, 1)?.checked_add(3)?;
    let next = marker(input, begin, 1).unwrap_or(input.len());
    let payload = input.get(begin..next)?;
    let length = if trim_zeros {
        payload.iter().rposition(|&b| b != 0).map_or(0, |p| p + 1)
    } else {
        payload.len()
    };
    Some(NalRange { offset: begin, length, next })
}

fn next_prefixed(input: &[u8], offset: usize, width: usize) -> Option<NalRange> {
    if !(1..=4).contains(&width) {
        return None;
    }
    let begin = offset.checked_add(width)?;
    let header = input.get(offset..begin)?;
    // Every supported width fits u32. Clamp a truncated final NAL to the
    // actual bytes, as the old decoder did for damaged packets.
    let declared = header.iter().fold(0_u32, |length, &b| (length << 8) | u32::from(b));
    let length = (declared as usize).min(input.len().checked_sub(begin)?);
    let next = begin.checked_add(length)?;
    Some(NalRange { offset: begin, length, next })
}

fn unescape_into(input: &[u8], output: &mut [u8]) -> Option<usize> {
    if output.len() < input.len() {
        return None;
    }
    let mut read = 0;
    let mut written = 0_usize;
    // Most compressed bytes are not emulation-prevention bytes. Skip over
    // each contiguous span with one bulk copy instead of copying per byte.
    while let Some(marker) = marker(input, read, 3) {
        let escape = marker.checked_add(2)?;
        let chunk = input.get(read..escape)?;
        let next = written.checked_add(chunk.len())?;
        output.get_mut(written..next)?.copy_from_slice(chunk);
        written = next;
        // Preserve existing recovery semantics: the old decoder resets its
        // count of consecutive zeros after discarding an escape byte.
        read = escape.checked_add(1)?;
    }
    let tail = input.get(read..)?;
    let end = written.checked_add(tail.len())?;
    output.get_mut(written..end)?.copy_from_slice(tail);
    written = end;
    Some(written)
}

/// Walk one NAL. prefix_bytes=0 selects Annex B, 1..=4 length-prefixed data.
/// trim_zeros is used only for Annex B; header probes retain trailing zeros.
/// Return 1 and a range on success, 0 on exhaustion/invalid parameters.
///
/// # Safety
/// Nonempty input must be valid for reads of `len` bytes and remain immutable
/// for the duration of this call. A nonnull result must be writable and
/// correctly aligned, and must not overlap input. Rust retains no pointer.
#[no_mangle]
pub unsafe extern "C" fn aidx_nal_next(
    data: *const u8, len: usize, offset: usize, prefix_bytes: usize, trim_zeros: u8,
    result: *mut NalRange,
) -> u8 {
    if result.is_null() || !result.is_aligned() || len > isize::MAX as usize
        || (len != 0 && data.is_null()) {
        return 0;
    }
    let input = if len == 0 { &[] } else {
        // SAFETY: nonempty range validity is the caller's contract.
        unsafe { core::slice::from_raw_parts(data, len) }
    };
    let range = if prefix_bytes == 0 {
        next_annex_b(input, offset, trim_zeros != 0)
    } else {
        next_prefixed(input, offset, prefix_bytes)
    };
    if let Some(range) = range {
        // SAFETY: result alignment checked above, writable/disjoint by contract.
        unsafe { result.write(range) };
        1
    } else {
        0
    }
}

/// Return the number of unescaped bytes, or usize::MAX for invalid arguments.
/// Caller gives output capacity at least len; neither buffer may alias.
///
/// # Safety
/// Nonempty data and output must be valid for reads and writes respectively
/// for len and capacity bytes, and must be disjoint. No pointer is retained.
#[no_mangle]
pub unsafe extern "C" fn aidx_rbsp_unescape(
    data: *const u8, len: usize, output: *mut u8, capacity: usize,
) -> usize {
    if len == 0 { return 0; }
    if data.is_null() || output.is_null() || len > isize::MAX as usize || capacity < len
        || capacity > isize::MAX as usize {
        return usize::MAX;
    }
    // SAFETY: FFI caller provides valid, nonoverlapping buffers.
    let input = unsafe { core::slice::from_raw_parts(data, len) };
    let out = unsafe { core::slice::from_raw_parts_mut(output, capacity) };
    unescape_into(input, out).unwrap_or(usize::MAX)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn walk(input: &[u8], prefix: usize, trim: bool) -> Vec<NalRange> {
        let mut found = Vec::new();
        let mut p = 0;
        while let Some(r) = if prefix == 0 { next_annex_b(input, p, trim) } else {
            next_prefixed(input, p, prefix)
        } {
            assert!(r.next > p && r.next <= input.len());
            assert!(r.offset <= r.next && r.length <= r.next - r.offset);
            found.push(r);
            p = r.next;
        }
        found
    }

    #[test]
    fn exact_markers_at_every_block_boundary() {
        for last in [1, 3] {
            for offset in 0..12 {
                for position in 0..40 {
                    let mut d = [last; 48];
                    d[position] = 0;
                    d[position + 1] = 0;
                    d[position + 2] = last;
                    let expected = d.get(offset..).and_then(|tail| {
                        tail.windows(3).position(|w| w == [0, 0, last])
                    }).map(|p| p + offset);
                    assert_eq!(marker(&d, offset, last), expected);
                }
            }
        }
    }

    #[test]
    fn annex_b_three_four_byte_and_empty_units() {
        let d = [9, 0, 0, 0, 1, 0x67, 0, 0, 0, 1, 0, 0, 1, 0x65, 0, 0];
        let expected = [
            NalRange { offset: 5, length: 1, next: 7 },
            NalRange { offset: 10, length: 0, next: 10 },
            NalRange { offset: 13, length: 1, next: 16 },
        ];
        assert_eq!(walk(&d, 0, true), expected);
        assert_eq!(walk(&d, 0, false).iter().map(|r| r.length).collect::<Vec<_>>(), [2, 0, 3]);
        assert!(walk(&[0, 0], 0, true).is_empty());
        assert_eq!(walk(&[0, 0, 1], 0, true)[0].length, 0);
    }

    #[test]
    fn length_prefixes_zero_truncated_and_max() {
        for w in 1..=4 {
            let mut d = vec![0; w];
            d.extend(vec![0xff; w]);
            d.extend([0x65, 0x99]);
            let r = walk(&d, w, true);
            assert_eq!(r.len(), 2);
            assert_eq!(r[0].length, 0);
            assert_eq!(r[1], NalRange { offset: w * 2, length: 2, next: w * 2 + 2 });
            assert!(next_prefixed(&d[..w-1], 0, w).is_none());
        }
        assert!(next_prefixed(&[0], 0, 0).is_none());
        assert!(next_prefixed(&[0], 0, 5).is_none());
        assert!(next_prefixed(&[0], usize::MAX, 4).is_none());
        assert!(next_annex_b(&[0, 0, 1], usize::MAX, true).is_none());
    }

    #[test]
    fn rbsp_compatibility_and_short_output() {
        let d = [0, 0, 3, 0, 0, 3, 3, 0, 0, 0, 3, 4, 0, 3, 0, 0, 3];
        let mut out = [0xcc; 17];
        let n = unescape_into(&d, &mut out).unwrap();
        assert_eq!(&out[..n], &[0, 0, 0, 0, 3, 0, 0, 0, 4, 0, 3, 0, 0]);
        assert_eq!(out[n], 0xcc);
        assert_eq!(unescape_into(&d, &mut [0; 16]), None);
        assert_eq!(unescape_into(&[], &mut []), Some(0));
    }

    #[test]
    fn ffi_defensive_parameter_checks() {
        let mut r = NalRange { offset: 0, length: 0, next: 0 };
        unsafe {
            assert_eq!(aidx_nal_next(std::ptr::null(), 1, 0, 0, 1, &mut r), 0);
            assert_eq!(aidx_nal_next(std::ptr::null(), 0, 0, 0, 1, &mut r), 0);
            assert_eq!(aidx_nal_next([0, 0, 1].as_ptr(), 3, 0, 0, 1, std::ptr::null_mut()), 0);
            let input = [0, 0, 3];
            let mut out = [0xcc; 2];
            assert_eq!(aidx_rbsp_unescape(input.as_ptr(), 3, out.as_mut_ptr(), 2), usize::MAX);
            assert_eq!(out, [0xcc; 2]);
            assert_eq!(aidx_rbsp_unescape(std::ptr::null(), 0, std::ptr::null_mut(), 0), 0);
        }
    }
}
