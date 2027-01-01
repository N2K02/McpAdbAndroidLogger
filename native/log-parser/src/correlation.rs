//! Bounded context planning for already classified incident rows. Kotlin owns
//! canonical UID/PID identity, textual classification/redaction and attribution.
//! Only per-snapshot ordinal keys, timestamps and two flags cross the boundary.
use core::slice;

const MAX_ROWS: usize = 2000;
const MAX_WINDOW_ROWS: usize = 192;
const MAX_WINDOW_MS: i64 = 2000;

fn plan(keys_flags: &[i32], times: &[i64], out: &mut [i32]) -> bool {
    let n = times.len();
    if n > MAX_ROWS || keys_flags.len() != 2 * n || out.len() != 2 * n {
        return false;
    }
    if times.iter().any(|&t| t < 0) || times.windows(2).any(|w| w[0] > w[1]) {
        return false;
    }
    let mut last = [-1_i32; MAX_ROWS + 1];
    for i in (0..n).rev() {
        let key = keys_flags[2 * i];
        let flag = keys_flags[2 * i + 1];
        if key < 0 || key as usize > n || !(0..=3).contains(&flag) || (key == 0 && flag != 0) {
            return false;
        }
        out[2 * i] = if key == 0 { -1 } else { last[key as usize] };
        out[2 * i + 1] = -1;
        if key != 0 { last[key as usize] = i as i32; }
    }
    for i in 0..n {
        // Bit 0 is a classified marker. Bit 1 is an AndroidRuntime fatal
        // boundary for the same ordinal identity, never for another process.
        if keys_flags[2 * i + 1] & 1 == 0 { continue; }
        let mut cursor = out[2 * i];
        let mut count = 0_i32;
        while cursor >= 0 {
            let j = cursor as usize;
            if j >= n || j <= i || j - i >= MAX_WINDOW_ROWS ||
                times[j] - times[i] > MAX_WINDOW_MS || keys_flags[2 * j + 1] & 2 != 0 {
                break;
            }
            count += 1;
            cursor = out[2 * j];
        }
        out[2 * i + 1] = count;
    }
    true
}

/// C bridge guarantees live nonoverlapping arrays and validates bounds. No
/// allocation, global state, text, platform identity or filesystem access.
#[no_mangle]
pub unsafe extern "C" fn n2k02_incident_context(
    keys_flags: *const i32, times: *const i64, n: usize, out: *mut i32, capacity: usize
) -> i32 {
    if keys_flags.is_null() || times.is_null() || out.is_null() || n > MAX_ROWS || capacity != n * 2 {
        return -1;
    }
    // SAFETY: C has bounded and copied all three live buffers; Rust does not retain them.
    let keys_flags = unsafe { slice::from_raw_parts(keys_flags, n * 2) };
    let times = unsafe { slice::from_raw_parts(times, n) };
    let out = unsafe { slice::from_raw_parts_mut(out, capacity) };
    if plan(keys_flags, times, out) { 0 } else { -1 }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn oracle(keys_flags: &[i32], times: &[i64]) -> Vec<i32> {
        let n = times.len();
        let mut result = vec![-1;n*2];
        for i in 0..n {
            let key=keys_flags[i*2];
            if key==0 {continue;}
            result[i*2]=(i+1..n).find(|&j|keys_flags[j*2]==key).map_or(-1,|j|j as i32);
            if keys_flags[i*2+1]&1==0 {continue;}
            result[i*2+1]=(i+1..n.min(i+MAX_WINDOW_ROWS))
                .take_while(|&j|times[j]-times[i]<=MAX_WINDOW_MS)
                .filter(|&j|keys_flags[j*2]==key)
                .take_while(|&j|keys_flags[j*2+1]&2==0).count() as i32;
        }
        result
    }
    #[test]
    fn exact_window_and_same_identity_fatal_boundaries() {
        let mut k=vec![0;200*2];
        for i in 0..200 { k[i*2]=1; }
        k[1]=3; k[2*5]=2; k[2*5+1]=3;
        let mut t=vec![100;200]; t[193..].fill(2101);
        let mut out=vec![0;400];
        assert!(plan(&k,&t,&mut out));assert_eq!(out[1],190);
        k[2*190+1]=3;
        assert!(plan(&k,&t,&mut out));assert_eq!(out[1],188);
        assert_eq!(out,oracle(&k,&t));
    }
    #[test]
    fn malformed_shape_keys_flags_time_and_overflow() {
        let mut out=vec![0;4];
        for (k,t) in [
            (vec![1,1,1],vec![0,0]),(vec![3,1,1,0],vec![0,0]),
            (vec![0,1,1,0],vec![0,0]),(vec![1,4,1,0],vec![0,0]),
            (vec![1,1,1,0],vec![2,1]),(vec![1,1,1,0],vec![-1,0])
        ] { assert!(!plan(&k,&t,&mut out)); }
        assert!(plan(&[1,3,1,0], &[0,i64::MAX], &mut out));assert_eq!(out[1],0);
        assert!(!plan(&[1,1,1,0], &[0,0], &mut out[..3]));
        assert!(!plan(&vec![0;4002],&vec![0;2001],&mut vec![0;4002]));
    }
    #[test]
    fn generated_parity_against_independent_forward_scan() {
        let mut seed=0x9f451u64;
        for case in 0..500 {
            let n=if case%10==0 {2000}else{case%250};
            let mut k=vec![0;n*2];let mut t=vec![0;n];
            let mut now=10_i64;
            for i in 0..n {
                seed=seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                k[2*i]=(seed as usize%(n.min(20)+1)) as i32;
                k[2*i+1]=if k[2*i]==0 {0}else{((seed>>12)&3) as i32};
                now+=(seed>>32).wrapping_rem(100) as i64;t[i]=now;
            }
            let mut out=vec![0;n*2];
            assert!(plan(&k,&t,&mut out));assert_eq!(out,oracle(&k,&t));
        }
    }
}
