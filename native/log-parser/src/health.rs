//! Numeric local health classification, no strings or identifiers.
fn flags(v: &[i64]) -> i32 {
    if v.len()!=10 || !(900_000..=2_700_000).contains(&v[0]) { return 0; }
    let ms=v[0];
    let mut out=0;
    if (300..=10_000).contains(&v[1]) && v[1]*3_600_000>=800*ms {out|=1;}
    if (1..=1_000_000_000_000).contains(&v[3]) && (0..=v[3]).contains(&v[2])
        && (0..=ms).contains(&v[4]) && v[4]*4>=ms && v[2]*100>=v[3]*60 {out|=2;}
    if (0..=8).contains(&v[5]) && (0..=8).contains(&v[6]) {out|=4;}
    if (1..=ms).contains(&v[8]) && (v[8]..=ms).contains(&v[9])
        && v[8]*10>=ms*9 && (0..=v[8]).contains(&v[7]) && v[7]*2>=v[8] {out|=8;}
    out
}
// SAFETY: synchronous JNI bridge supplies a checked ten-element buffer.
#[no_mangle]
pub unsafe extern "C" fn n2k02_health_flags(v:*const i64,n:usize)->i32 {
    if v.is_null() || n!=10 {return -1;}
    flags(unsafe{core::slice::from_raw_parts(v,n)})
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn threshold_and_missing_evidence() {
        assert_eq!(flags(&[900_000,300,600,1000,225000,8,8,450000,900000,900000]),15);
        assert_eq!(flags(&[900_000,299,599,1000,225000,8,9,449999,900000,900000]),0);
        assert_eq!(flags(&[900_000,-1,-1,-1,-1,-1,-1,-1,-1,-1]),0);
        assert_eq!(flags(&[899_999,300,600,1000,225000,8,8,450000,900000,900000]),0);
    }
    #[test] fn overflow_and_invalid_bounds_fail_closed() {
        assert_eq!(flags(&[900_000,i64::MAX,i64::MAX,i64::MAX,i64::MAX,-1,-1,i64::MAX,i64::MAX,i64::MAX]),0);
        assert_eq!(flags(&[]),0);
        assert_eq!(flags(&[900_000,300,600,1000,1,0,0,900000,900000,899999]),5);
    }
}
