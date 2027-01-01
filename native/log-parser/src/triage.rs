//! Crash aggregation over ephemeral numeric identities assigned after the managed
//! authorization, signature extraction and redaction steps. No log text enters
//! this function. Keep exact evidence-row counts and first-occurrence tie order.
const LIMIT: usize = 200;
const STRIDE: usize = 8;
const MAX_GROUPS: usize = 50;

#[derive(Clone, Copy)]
struct Group {
    count: i64,
    first: i64,
    last: i64,
    tags: [i64; 4],
}
const EMPTY: Group = Group { count: 0, first: 0, last: 0, tags: [-1; 4] };

fn aggregate(keys: &[i32], times: &[i64], limit: usize, out: &mut [i64]) -> Option<usize> {
    let n = times.len();
    if n > LIMIT || keys.len() != 2*n || !(1..=MAX_GROUPS).contains(&limit)
        || out.len() < STRIDE*limit {
        return None;
    }
    let mut groups = [EMPTY; LIMIT];
    let mut used = 0usize;
    for (pair, &time) in keys.chunks_exact(2).zip(times) {
        let id = usize::try_from(pair[0]).ok()?;
        let tag = i64::from(pair[1]);
        // IDs are dense in first-seen order, not caller-supplied string hashes.
        if id >= n || id > used || tag < 0 || tag >= n as i64 {
            return None;
        }
        if id == used { used += 1; }
        let g = &mut groups[id];
        if g.count == 0 {
            g.first = time;
            g.last = time;
        } else {
            g.first = g.first.min(time);
            g.last = g.last.max(time);
        }
        g.count += 1;
        if !g.tags.contains(&tag) {
            if let Some(slot) = g.tags.iter_mut().find(|v| **v == -1) {
                *slot = tag;
            }
        }
    }
    // Select the largest groups in stable first-occurrence order without
    // allocating a vector or sorting the full input.
    let count = limit.min(used);
    for record in out.chunks_exact_mut(STRIDE).take(count) {
        let mut id = 0;
        for i in 1..used {
            if groups[i].count > groups[id].count { id = i; }
        }
        let g = groups[id];
        if g.count <= 0 { return None; }
        record.copy_from_slice(&[id as i64, g.count, g.first, g.last,
                                g.tags[0],g.tags[1],g.tags[2],g.tags[3]]);
        groups[id].count = 0;
    }
    Some(count * STRIDE)
}

/// SAFETY: the JNI C bridge bounds all lengths and keeps non-overlapping
/// fixed-size primitive buffers alive for this synchronous call.
#[no_mangle]
pub unsafe extern "C" fn n2k02_crash_triage(keys: *const i32, n: usize,
    times: *const i64, limit: usize, output: *mut i64, capacity: usize) -> i32 {
    if keys.is_null() || times.is_null() || output.is_null()
        || n > LIMIT || !(1..=MAX_GROUPS).contains(&limit) || capacity != limit*STRIDE {
        return -1;
    }
    let keys = unsafe { core::slice::from_raw_parts(keys, n*2) };
    let times = unsafe { core::slice::from_raw_parts(times, n) };
    let out = unsafe { core::slice::from_raw_parts_mut(output, capacity) };
    aggregate(keys, times, limit, out).map_or(-1, |len| len as i32)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn stable_ties_out_of_order_times_and_distinct_tags() {
        let mut out = [0; 16];
        assert_eq!(aggregate(&[0,1,1,0,0,1,1,2], &[9,10,3,5], 2, &mut out), Some(16));
        assert_eq!(out, [0,2,3,9,1,-1,-1,-1, 1,2,5,10,0,2,-1,-1]);
    }
    #[test]
    fn bounded_tags_and_group_limit() {
        let mut out = [0; 8];
        assert_eq!(aggregate(&[0,0,0,1,0,2,0,3,0,4,1,5], &[0,1,2,3,4,5], 1, &mut out), Some(8));
        assert_eq!(out, [0,5,0,4,0,1,2,3]);
    }
    #[test]
    fn malformed_dimensions_and_id_sequence_fail_closed() {
        let mut out=[0; 8];
        for keys in [[1,0],[0,-1],[0,1],[-1,0]] {
            assert_eq!(aggregate(&keys,&[1],1,&mut out),None);
        }
        assert_eq!(aggregate(&[],&[1],1,&mut out),None);
        assert_eq!(aggregate(&[],&[],0,&mut out),None);
        assert_eq!(aggregate(&[],&[],1,&mut out),Some(0));
        assert_eq!(aggregate(&[0,0],&[1],1,&mut []),None);
        assert_eq!(aggregate(&[0;402],&[0;201],1,&mut out),None);
    }
}
