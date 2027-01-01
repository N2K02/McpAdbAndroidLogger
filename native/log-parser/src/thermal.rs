//! Summarize a single snapshot before the display row cap. Each pair holds
//! an allowlisted sensor type and the IEEE-754 bits of a Celsius reading.
//! The status of a single sensor never determines device throttling.
use core::slice;

const MAX_UNITS: usize = 4096;
fn peaks(rows: &[i64]) -> Option<[i64; 4]> {
    if rows.len() > MAX_UNITS || rows.len() % 2 != 0 {
        return None;
    }
    let mut out = [0_i64; 4];
    for pair in rows.chunks_exact(2) {
        let slot = out.get_mut(usize::try_from(pair[0]).ok()?)?;
        let value = f64::from_bits(pair[1] as u64);
        if !(0.1..=180.0).contains(&value) {
            return None;
        }
        // Positive finite doubles have monotonically increasing bit patterns.
        *slot = (*slot).max(pair[1]);
    }
    Some(out)
}

/// # Safety
/// The JNI bridge owns n readable i64 values and four writable output slots
/// in distinct aligned arrays for this synchronous call.
#[no_mangle]
pub unsafe extern "C" fn n2k02_thermal_peaks(raw: *const i64, n: usize, out: *mut i64) -> i32 {
    if raw.is_null() || out.is_null() || n > MAX_UNITS {
        return -1;
    }
    // SAFETY: bounded stack arrays owned by the bridge for the call duration.
    let rows = unsafe { slice::from_raw_parts(raw, n) };
    match peaks(rows) {
        Some(result) => {
            unsafe { slice::from_raw_parts_mut(out, 4) }.copy_from_slice(&result);
            0
        }
        None => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn bits(v: f64) -> i64 { v.to_bits() as i64 }

    #[test]
    fn peak_across_full_snapshot_and_absent_types() {
        let mut rows = [0, bits(33.5)].repeat(32);
        rows.extend([3, bits(31.0), 0, bits(72.0), 0, bits(40.0)]);
        assert_eq!(peaks(&rows), Some([bits(72.0), 0, 0, bits(31.0)]));
        assert_eq!(peaks(&[]), Some([0; 4]));
    }

    #[test]
    fn malformed_input_is_rejected() {
        for v in [0.0, f64::NAN, f64::INFINITY, -1.0, 180.1] {
            assert_eq!(peaks(&[1, bits(v)]), None);
        }
        assert_eq!(peaks(&[-1, bits(50.0)]), None);
        assert_eq!(peaks(&[4, bits(50.0)]), None);
        assert_eq!(peaks(&[0]), None);
        assert_eq!(peaks(&[0, bits(1.0)].repeat(2049)), None);
    }
}
