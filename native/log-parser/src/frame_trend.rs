//! A within-window signal, never attribution to a package release. Compare
//! three consecutive groups in a single gfxinfo profile. A temporal break,
//! duplicate or malformed record makes the comparison unavailable.
use core::slice;

const GROUP: usize = 30;
const UNITS: usize = 3 * GROUP * 2;
fn trend(rows: &[i64], budget_ns: i64) -> Option<i32> {
    if rows.len() != UNITS || !(5_000_000..=50_000_000).contains(&budget_ns) {
        return None;
    }
    let mut previous = 0;
    let mut slow = [0_i32; 3];
    for (i, frame) in rows.chunks_exact(2).enumerate() {
        let (start, duration) = (frame[0], frame[1]);
        if start <= previous || (i > 0 && start - previous > 1_000_000_000)
            || !(1..=10_000_000_000).contains(&duration)
            || start.checked_add(duration).is_none() {
            return None;
        }
        previous = start;
        if duration > budget_ns {
            slow[i / GROUP] += 1;
        }
    }
    // Both later groups must have at least six extra slow frames (+20pp).
    // A single burst should not be called sustained deterioration.
    let flag = i32::from(slow[1].min(slow[2]) >= slow[0] + 6);
    Some(slow[0] | slow[1] << 8 | slow[2] << 16 | flag << 24)
}

/// # Safety
/// Caller owns a live, aligned, readable array of n i64 values for this call.
#[no_mangle]
pub unsafe extern "C" fn n2k02_frame_trend(raw: *const i64, n: usize, budget: i64) -> i32 {
    if raw.is_null() || n != UNITS { return -1; }
    // SAFETY: the bridge copied exactly 180 values into its stack array.
    trend(unsafe { slice::from_raw_parts(raw, n) }, budget).unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;
    const BUDGET: i64 = 16_670_000;
    fn trace(counts: [usize; 3]) -> [i64; UNITS] {
        let mut v = [0; UNITS];
        for (i, pair) in v.chunks_exact_mut(2).enumerate() {
            pair[0] = 1 + i as i64 * 20_000_000;
            pair[1] = BUDGET + i64::from(i % GROUP < counts[i / GROUP]);
        }
        v
    }
    #[test]
    fn both_windows_required_and_equal_budget_is_on_time() {
        assert_eq!(trend(&trace([2,8,9]), BUDGET), Some(0x01090802));
        assert_eq!(trend(&trace([2,7,30]), BUDGET), Some(0x001e0702));
        assert_eq!(trend(&trace([0,30,0]), BUDGET), Some(0x00001e00));
        assert_eq!(trend(&trace([0,0,0]), BUDGET), Some(0));
    }
    #[test]
    fn rejects_discontinuous_invalid_or_incomplete_data() {
        let data = trace([1,2,3]);
        assert_eq!(trend(&data[2..], BUDGET), None);
        assert_eq!(trend(&data, -1), None);
        for (index, value) in [(0,-1),(2,1),(3,0),(3,i64::MAX),(178,9_000_000_000)] {
            let mut v = data;
            v[index] = value;
            assert_eq!(trend(&v, BUDGET), None);
        }
    }
}
