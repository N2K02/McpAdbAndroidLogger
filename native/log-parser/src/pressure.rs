//! A small numeric reducer for already allowlisted Perfetto psi tracks. Kotlin
//! owns CSV decoding, names and device access, Rust owns group validation,
//! sorting, duplicate/reset detection and bounded window reduction.
use core::slice;
const MAX_POINTS:usize=100;
const TYPES:usize=6;
const STRIDE:usize=4;
const OUT_STRIDE:usize=5;
#[derive(Clone,Copy)]
struct Point{kind:usize,track:i64,ts:i64,value:f64}
const EMPTY:Point=Point{kind:0,track:0,ts:0,value:0.0};

fn reduce(raw:&[i64],out:&mut[i64])->Option<usize>{
    if raw.len()%STRIDE!=0||raw.len()/STRIDE>MAX_POINTS||out.len()<TYPES*OUT_STRIDE{return None;}
    let n=raw.len()/STRIDE;
    let mut points=[EMPTY;MAX_POINTS];
    let mut order=[usize::MAX;TYPES];
    let mut tracks=[-1_i64;TYPES];
    let mut mixed=[false;TYPES];
    for (i,p) in raw.chunks_exact(STRIDE).enumerate(){
        let k=usize::try_from(p[0]).ok()?;
        let value=f64::from_bits(p[3] as u64);
        if k>=TYPES||p[1]<0||p[2]<0||!value.is_finite()||!(0.0..=9.0e18).contains(&value){return None;}
        if order[k]==usize::MAX{order[k]=i;tracks[k]=p[1];}
        else if tracks[k]!=p[1]{mixed[k]=true;}
        points[i]=Point{kind:k,track:p[1],ts:p[2],value};
    }
    // Timestamp ties are rejected below; unstable ordering cannot change valid output.
    points[..n].sort_unstable_by_key(|p|(p.kind,p.ts));
    let mut used=0usize;
    for i in 0..n{
        let kind=raw[i*STRIDE] as usize;
        // Preserve Kotlin linked-map first-seen metric order; CPU full undefined.
        if order[kind]!=i||kind==3||mixed[kind]{continue;}
        let first=points[..n].partition_point(|p|p.kind<kind);
        let last=points[..n].partition_point(|p|p.kind<=kind);
        let samples=&points[first..last];
        if samples.len()<2||samples.iter().any(|p|p.track!=tracks[kind])||
            samples.windows(2).any(|w|w[1].ts<=w[0].ts||w[1].value<w[0].value){continue;}
        let a=samples.first()?; let b=samples.last()?;
        let duration=b.ts-a.ts;
        let delta=b.value-a.value;
        if !(250_000_000..=7_000_000_000).contains(&duration)||delta>duration as f64{continue;}
        let row=&mut out[used..used+OUT_STRIDE];
        row[0]=kind as i64;row[1]=samples.len() as i64;row[2]=duration;
        row[3]=delta.to_bits() as i64;row[4]=b.value.to_bits() as i64;
        used+=OUT_STRIDE;
    }
    Some(used)
}

// SAFETY: checked synchronous C/JNI buffers; no persistent native state.
#[no_mangle]
pub unsafe extern "C" fn n2k02_pressure_reduce(raw:*const i64,n:usize,out:*mut i64,cap:usize)->i32{
    if raw.is_null()||out.is_null()||n>MAX_POINTS*STRIDE||cap!=TYPES*OUT_STRIDE{return -1;}
    reduce(unsafe{slice::from_raw_parts(raw,n)},unsafe{slice::from_raw_parts_mut(out,cap)})
        .map_or(-1,|used|used as i32)
}

#[cfg(test)]
mod tests{
    use super::*;
    fn point(k:i64,track:i64,ts:i64,value:f64)->[i64;4]{[k,track,ts,value.to_bits() as i64]}
    #[test] fn unordered_track_points_and_exact_values(){
        let raw=[point(4,9,600_000_000,110.0),point(0,4,300_000_000,200.0),
            point(4,9,100_000_000,10.0),point(0,4,900_000_000,400.0)].concat();
        let mut out=[0;30];assert_eq!(reduce(&raw,&mut out),Some(10));
        assert_eq!(&out[..3],&[4,2,500_000_000]);assert_eq!(f64::from_bits(out[3] as u64),100.0);
        assert_eq!(&out[5..8],&[0,2,600_000_000]);assert_eq!(f64::from_bits(out[8] as u64),200.0);
    }
    #[test] fn rejects_mixed_tracks_duplicates_reset_undefined_cpu_full_and_impossible_stalls(){
        for raw in [
            [point(0,1,1,0.0),point(0,2,500_000_001,1.0)].concat(),
            [point(0,1,1,0.0),point(0,1,1,1.0)].concat(),
            [point(0,1,1,10.0),point(0,1,500_000_001,1.0)].concat(),
            [point(3,1,1,0.0),point(3,1,500_000_001,1.0)].concat(),
            [point(0,1,1,0.0),point(0,1,500_000_001,500_000_001.0)].concat(),
            [point(0,1,1,0.0),point(0,1,249_999_999,1.0)].concat()
        ]{assert_eq!(reduce(&raw,&mut [0;30]),Some(0));}
    }
    #[test] fn malformed_and_overflow_boundaries(){
        assert_eq!(reduce(&[1,2,3],&mut [0;30]),None);
        assert_eq!(reduce(&point(6,1,0,0.0),&mut [0;30]),None);
        assert_eq!(reduce(&point(0,1,0,f64::NAN),&mut [0;30]),None);
        assert_eq!(reduce(&vec![0;404],&mut [0;30]),None);
        let raw=[point(0,1,i64::MAX-500_000_000,0.0),point(0,1,i64::MAX,10.0)].concat();
        assert_eq!(reduce(&raw,&mut [0;30]),Some(5));
    }
}
