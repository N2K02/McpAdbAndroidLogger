//! Fast path for canonical ASCII `logcat -v uid -v epoch` snapshots.
//! Non-canonical/Unicode rows are deliberately delegated to the existing Kotlin parser.
//! Offsets are UTF-16 code units into the original String; no text leaves the app.
//! GPL-3.0-or-later; grammar in LogFoxParser.kt adapted from LogFox.
//! LogFox copyright (C) 2022–2026 Maksim Zoteev, see THIRD_PARTY_NOTICES.md.
#![cfg_attr(not(test), no_std)]
use core::slice;

// The native parser needs neither Rust allocation nor the full std library. Keep
// APK payload small; a violated invariant cannot unwind into JNI.
#[cfg(not(test))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo<'_>) -> ! {
    extern "C" { fn abort() -> !; }
    unsafe { abort() }
}

// Must match bridge.c and NativeLogRows.kt. Bounds cap the native scratch memory
// independently of the Android transport's 4 MiB response limit.
const STRIDE: usize = 15;
const MAX_UNITS: usize = 4 * 1024 * 1024;
const MAX_ROWS: usize = 8192;

#[inline]
fn whitespace(c: u16) -> bool {
    c == 32 || c == 9
}
#[inline]
fn digit(c: u16) -> bool {
    (48..=57).contains(&c)
}
fn consume(row: &[u16], pos: &mut usize, predicate: impl Fn(u16) -> bool) -> bool {
    let start = *pos;
    while row.get(*pos).is_some_and(|&c| predicate(c)) {
        *pos += 1;
    }
    *pos != start
}

/// Returns fast-path ranges relative to the original row. None means that this
/// complete row must be parsed by Kotlin, not discarded. In particular, Java and
/// Rust do not have identical whitespace/line-terminator or Unicode regex rules.
fn canonical(row: &[u16]) -> Option<[usize; 13]> {
    if row.iter().any(|&c| c != 9 && !(32..=126).contains(&c)) {
        return None;
    }
    let mut pos = 0;
    consume(row, &mut pos, whitespace);
    let end = row.iter().rposition(|&c| !whitespace(c))? + 1;
    let row = &row[..end];
    let time_start = pos;
    if !consume(row, &mut pos, digit) || !(10..=13).contains(&(pos - time_start)) || row.get(pos) != Some(&46) {
        return None;
    }
    pos += 1;
    if !consume(row, &mut pos, digit) {
        return None;
    }
    let time_end = pos;
    if !consume(row, &mut pos, whitespace) { return None; }
    let uid_start = pos;
    if !consume(row, &mut pos, |c| !whitespace(c)) { return None; }
    let uid_end = pos;
    if !consume(row, &mut pos, whitespace) { return None; }
    let pid_start = pos;
    if !consume(row, &mut pos, digit) { return None; }
    let pid_end = pos;
    if !consume(row, &mut pos, whitespace) { return None; }
    let tid_start = pos;
    if !consume(row, &mut pos, digit) { return None; }
    let tid_end = pos;
    if !consume(row, &mut pos, whitespace) { return None; }
    let level = pos;
    if !matches!(row.get(pos).copied(), Some(86 | 68 | 73 | 87 | 69 | 70)) { return None; }
    pos += 1;
    if !consume(row, &mut pos, whitespace) { return None; }
    let tag_start = pos;
    // Regex requires >=1 tag character; ambiguous blank/delimiter-first tags
    // and other noncanonical forms are left to Kotlin.
    let colon = row.get(pos..)?.iter().position(|&c| c == 58)? + pos;
    if colon == tag_start { return None; }
    let mut tag_end = colon;
    while tag_end > tag_start && whitespace(row[tag_end - 1]) { tag_end -= 1; }
    if tag_start == tag_end { return None; }
    let mut message = colon + 1;
    if row.get(message).copied().is_some_and(whitespace) { message += 1; }
    Some([time_start, time_end, uid_start, uid_end, pid_start, pid_end,
        tid_start, tid_end, level, tag_start, tag_end, message, end])
}

fn scan(input: &[u16], output: &mut [i32]) -> Option<usize> {
    if input.len() > MAX_UNITS { return None; }
    let mut start = 0;
    let mut end = 0;
    let mut used = 0;
    loop {
        while end < input.len() && !matches!(input[end], 10 | 13) { end += 1; }
        if used / STRIDE >= MAX_ROWS { return None; }
        let record = output.get_mut(used..used + STRIDE)?;
        record[0] = start as i32;
        record[1] = end as i32;
        if let Some(ranges) = canonical(&input[start..end]) {
            // All thirteen remaining slots are assigned; no pre-clear needed.
            for (out, offset) in record[2..].iter_mut().zip(ranges) {
                *out = (start + offset) as i32;
            }
        } else {
            record[2] = -1;
            // A fallback row must never expose stale offsets from a previous scan.
            record[3..].fill(0);
        }
        used += STRIDE;
        if end == input.len() { return Some(used); }
        end += if input[end] == 13 && input.get(end + 1) == Some(&10) { 2 } else { 1 };
        start = end;
    }
}

/// Count exact row capacity before allocating the native output; an 80 kB
/// snapshot with only 50 rows should not pay for an 8,192-row scratch buffer.
fn row_count(input: &[u16]) -> Option<usize> {
    let mut rows = 1usize;
    let mut previous_cr = false;
    for &c in input {
        if c == 13 || (c == 10 && !previous_cr) {
            rows += 1;
            if rows > MAX_ROWS { return None; }
        }
        previous_cr = c == 13;
    }
    Some(rows)
}

#[no_mangle]
pub unsafe extern "C" fn n2k02_log_count_utf16(input: *const u16, length: usize) -> i32 {
    if input.is_null() || length > MAX_UNITS { return -1; }
    // SAFETY: same validated, live JNI string buffer as n2k02_log_scan_utf16.
    let input = unsafe { slice::from_raw_parts(input, length) };
    row_count(input).map_or(-1, |n| n as i32)
}

/// C/JNI boundary; returns offset count, or -1 to request a complete Kotlin fallback.
/// The caller guarantees live, nonoverlapping buffers of the advertised lengths. All
/// parsing after this boundary is safe Rust; no per-row allocation or persisting input.
#[no_mangle]
pub unsafe extern "C" fn n2k02_log_scan_utf16(input: *const u16, length: usize,
                                           output: *mut i32, capacity: usize) -> i32 {
    if input.is_null() || output.is_null() || length > MAX_UNITS || capacity > MAX_ROWS * STRIDE {
        return -1;
    }
    // SAFETY: bridge validates these bounds and keeps both buffers alive until the call returns.
    let input = unsafe { slice::from_raw_parts(input, length) };
    let output = unsafe { slice::from_raw_parts_mut(output, capacity) };
    scan(input, output).map_or(-1, |n| n as i32)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn units(s: &str) -> Vec<u16> { s.encode_utf16().collect() }
    fn part(row: &[u16], a: usize, b: usize) -> String { String::from_utf16(&row[a..b]).unwrap() }
    #[test]
    fn padded_row_ranges_and_exact_message_whitespace() {
        let row = units(" 1720012345.123\troot 001 23 F libc    :  fatal: a  \t");
        let r = canonical(&row).unwrap();
        for (a, b, value) in [(0,1,"1720012345.123"),(2,3,"root"),(4,5,"001"),(6,7,"23"),
            (9,10,"libc"),(11,12," fatal: a")] {
            assert_eq!(part(&row, r[a], r[b]), value);
        }
        assert_eq!(row[r[8]], b'F' as u16);
        let empty = units("1720012345.0 1 2 3 I tag:    ");
        let r = canonical(&empty).unwrap();
        assert_eq!(r[11], r[12]);
    }
    #[test]
    fn unusual_and_invalid_rows_delegate() {
        for row in ["123.0 1 2 3 E tag: broken", "1720012345. 1 2 3 E tag: broken",
            "1720012345.0 1 -2 3 E tag: hi", "1720012345.0 1 2 3 X tag: hi",
            "1720012345.0 1 2 3 E :x: hi", "1720012345.0 1 2 3 E  : hi",
            "1720012345.0 1 2 3 E tag: é", "1720012345.0 1 2 3 E tag: \u{2028}",
            "\u{2003}1720012345.0 1 2 3 E tag: hi", ""] {
            assert!(canonical(&units(row)).is_none(), "{row:?}");
        }
    }
    #[test]
    fn split_crlf_cr_lf_and_preserve_trailing_empty_row() {
        let input = units("a\r\nb\rc\n");
        let mut out = [0; STRIDE * 4];
        assert_eq!(row_count(&input), Some(4));
        assert_eq!(scan(&input, &mut out), Some(STRIDE*4));
        let ranges: Vec<_> = out.chunks_exact(STRIDE).map(|r| (r[0],r[1],r[2])).collect();
        assert_eq!(ranges, vec![(0,1,-1),(3,4,-1),(5,6,-1),(7,7,-1)]);
    }
    #[test]
    fn reused_output_overwrites_every_record_slot() {
        let input = units("1720012345.0 1 2 3 I tag: hello\r\ninvalid\n1720012345.1 1 2 3 W tag: later\n");
        let mut clean = [0; STRIDE * 5];
        let mut dirty = [i32::MAX; STRIDE * 5];
        let used = scan(&input, &mut clean).unwrap();
        assert_eq!(scan(&input, &mut dirty), Some(used));
        assert_eq!(&dirty[..used], &clean[..used]);
        assert_eq!(dirty[2], clean[2]);
        assert_eq!(dirty[STRIDE + 2], -1);
        assert!(dirty[STRIDE + 3..2 * STRIDE].iter().all(|&v| v == 0));
        assert!(dirty[used..].iter().all(|&v| v == i32::MAX));
    }
    #[test]
    fn bounded_capacity_and_lengths() {
        let mut out = [0; STRIDE];
        assert!(scan(&units("a\nb"), &mut out).is_none());
        assert!(scan(&vec![32; MAX_UNITS + 1], &mut out).is_none());
        let mut out = vec![0; (MAX_ROWS+1)*STRIDE];
        assert!(row_count(&vec![10; MAX_ROWS]).is_none());
        assert!(scan(&vec![10; MAX_ROWS], &mut out).is_none());
        assert_eq!(scan(&vec![10; MAX_ROWS-1], &mut out), Some(MAX_ROWS*STRIDE));
    }
    #[test]
    fn generated_arbitrary_utf16_never_panics_and_preserves_record_bounds() {
        let mut state = 0x8e3a2211u32;
        let mut out = [0; 65*STRIDE];
        for len in 0..=64 {
            for _ in 0..100 {
                let input: Vec<_> = (0..len).map(|_| {
                    state = state.wrapping_mul(1664525).wrapping_add(1013904223);
                    if state & 7 == 0 { (state % 128) as u16 } else { (state >> 16) as u16 }
                }).collect();
                let n = scan(&input, &mut out).unwrap();
                assert_eq!(row_count(&input), Some(n / STRIDE));
                let records = &out[..n];
                assert_eq!(records[0], 0);
                assert_eq!(records[n - STRIDE + 1], len as i32);
                for row in records.chunks_exact(STRIDE) {
                    assert!(row[0] <= row[1] && row[1] <= len as i32);
                    if row[2] >= 0 {
                        assert!(row[2..].iter().all(|&v| v >= row[0] && v <= row[1]));
                    }
                }
            }
        }
    }
}

// Local preference cache only: flattened opaque i32 shape hashes, counts and
// civil dates. Stable bounded LRU order; no log strings/identifiers accepted.
const NOISE_MAX:usize=300;
const SHAPE_MAX:usize=512;
#[derive(Clone,Copy)]
struct NoiseSlot { shape:i32,count:i32,day:i32,used:bool,updated:bool }
const EMPTY_NOISE_SLOT:NoiseSlot=NoiseSlot{shape:0,count:0,day:0,used:false,updated:false};
const NOISE_TABLE:usize=1024;
// Fixed-size open addressing. At most 300+512 distinct keys occupy 1024 slots.
// The probe cap also bounds adversarial collisions and cannot loop forever.
fn slot(table:&[NoiseSlot;NOISE_TABLE],shape:i32)->Option<usize>{
    let mut h=shape as u32;
    h^=h>>16;h=h.wrapping_mul(0x7feb352d);h^=h>>15;
    let first=(h as usize)&(NOISE_TABLE-1);
    for i in 0..NOISE_TABLE {
        let pos=(first+i)&(NOISE_TABLE-1);
        if !table[pos].used||table[pos].shape==shape{return Some(pos)}
    }
    None
}
fn learn_noise(rows:&[i32], shapes:&[i32], today:i32, out:&mut[i32])->Option<usize>{
    if today<0||rows.len()%3!=0||rows.len()>NOISE_MAX*3||shapes.len()>SHAPE_MAX||out.len()!=NOISE_MAX*3{return None}
    let mut table=[EMPTY_NOISE_SLOT;NOISE_TABLE];
    let mut kept=0usize;
    for row in rows.chunks_exact(3){
        if !(1..=3).contains(&row[1])||row[2]<0{return None}
        let age=today as i64-row[2] as i64;
        if !(0..=21).contains(&age){continue}
        let pos=slot(&table,row[0])?;
        if table[pos].used{return None}
        table[pos]=NoiseSlot{shape:row[0],count:row[1],day:row[2],used:true,updated:false};
        kept+=1;
    }
    for &shape in shapes{
        let pos=slot(&table,shape)?;
        if table[pos].updated{return None}
        if table[pos].used{kept-=1;}else{table[pos]=NoiseSlot{shape,count:0,day:-1,used:true,updated:false};}
        table[pos].updated=true;
    }
    let mut skip=(kept+shapes.len()).saturating_sub(NOISE_MAX);
    let mut n=0usize;
    for row in rows.chunks_exact(3){
        if !(0..=21).contains(&(today as i64-row[2] as i64)){continue}
        let pos=slot(&table,row[0])?;
        if !table[pos].used||table[pos].updated{continue}
        if skip>0{skip-=1;continue}
        if n+3>out.len(){return None}
        out[n..n+3].copy_from_slice(row);n+=3;
    }
    for &shape in shapes{
        if skip>0{skip-=1;continue}
        let entry=table[slot(&table,shape)?];
        let count=if entry.day==today{entry.count}else{(entry.count+1).min(3)};
        if n+3>out.len(){return None}
        out[n..n+3].copy_from_slice(&[shape,count,today]);n+=3;
    }
    Some(n)
}
#[no_mangle]pub unsafe extern "C" fn n2k02_learn_noise(rows:*const i32,n:usize,shapes:*const i32,m:usize,today:i32,out:*mut i32,k:usize)->i32{
    if rows.is_null()||shapes.is_null()||out.is_null()||n>900||m>512||k!=900{return -1}
    learn_noise(unsafe{slice::from_raw_parts(rows,n)},unsafe{slice::from_raw_parts(shapes,m)},today,
        unsafe{slice::from_raw_parts_mut(out,k)}).map_or(-1,|len|len as i32)
}
#[cfg(test)]mod noise_tests{
    use super::*;
    #[test]fn recency_cap_and_order(){
        let mut out=[0;900];
        assert_eq!(learn_noise(&[1,3,2,2,2,30,3,3,32],&[2,4],31,&mut out),Some(6));
        assert_eq!(&out[..6],&[2,3,31,4,1,31]);
        let shapes:Vec<i32>=(0..512).collect();
        assert_eq!(learn_noise(&[],&shapes,31,&mut out),Some(900));
        assert_eq!(out[0],212);assert_eq!(out[897],511);
    }
    #[test]fn temporarily_evicted_key_keeps_its_prior_count(){
        let mut input=[0;900];for i in 0..300{input[3*i]=i as i32;input[3*i+1]=2;input[3*i+2]=10;}
        let mut out=[0;900];assert_eq!(learn_noise(&input,&[301,0],11,&mut out),Some(900));
        assert_eq!(&out[897..],&[0,3,11]);
    }
    #[test]fn same_day_and_invalid_bounds(){
        let mut out=[0;900];
        assert_eq!(learn_noise(&[1,2,9],&[1],9,&mut out),Some(3));assert_eq!(&out[..3],&[1,2,9]);
        assert_eq!(learn_noise(&[1,9,9],&[],9,&mut out),None);
        assert_eq!(learn_noise(&[1,2,0,1,2,31],&[],31,&mut out),Some(3));
        assert_eq!(learn_noise(&[1,2,31,1,2,31],&[],31,&mut out),None);
    }
}

// Reviewed incident grace decision, bounded inputs only, no filesystem access.
// Same boot requires both clocks; a genuine later boot can use wall time.
const INCIDENT_GRACE:i64=72*60*60*1000;
fn incident_due(mark_wall:i64,mark_elapsed:i64,mark_boot:i64,wall:i64,elapsed:i64,boot:i64)->bool{
    if mark_wall<0||mark_elapsed<0||wall<mark_wall||wall-mark_wall<INCIDENT_GRACE{return false}
    if mark_boot>=0&&boot>=0&&boot>mark_boot{return true}
    elapsed>=mark_elapsed&&elapsed-mark_elapsed>=INCIDENT_GRACE
}
#[no_mangle] pub unsafe extern "C" fn n2k02_incident_due(rows:*const i64,n:usize,wall:i64,elapsed:i64,boot:i64,out:*mut i32,m:usize)->i32{
    if rows.is_null()||out.is_null()||n>192||n%3!=0||m!=n/3{return -1}
    let input=unsafe{slice::from_raw_parts(rows,n)};
    let result=unsafe{slice::from_raw_parts_mut(out,m)};
    for (i,row) in input.chunks_exact(3).enumerate(){result[i]=incident_due(row[0],row[1],row[2],wall,elapsed,boot) as i32;}
    0
}
#[cfg(test)]mod incident_tests{
    use super::*;
    #[test]fn grace_exact_and_rollback(){
        assert!(!incident_due(100,20,1,100+INCIDENT_GRACE-1,20+INCIDENT_GRACE,1));
        assert!(!incident_due(100,20,1,100+INCIDENT_GRACE,20+INCIDENT_GRACE-1,1));
        assert!(incident_due(100,20,1,100+INCIDENT_GRACE,20+INCIDENT_GRACE,1));
        assert!(!incident_due(100,20,1,90,20+INCIDENT_GRACE,1));
        assert!(incident_due(100,20,1,100+INCIDENT_GRACE,0,2));
        assert!(!incident_due(100,20,-1,100+INCIDENT_GRACE,0,-1));
    }
}
mod triage;
mod health;

mod correlation;

mod battery;

mod pressure;

mod thermal;
mod frame_trend;
