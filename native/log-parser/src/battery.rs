//! Strict local-health or tolerant on-demand aggregate batterystats projection.
//! Input is limited to allowlisted awl/bt rows (no package or wakelock-tag rows),
//! output contains only numeric UID totals and battery epoch/realtime counters.
use core::slice;
const STRICT_MAX:usize=65_536;
const MAX_INPUT:usize=524_288;
const MAX_UIDS:usize=4096;
const SLOTS:usize=8192;
const MAX_COUNTER:i64=1_000_000_000_000;

fn eq(field:&[u16],ascii:&[u8])->bool{
    field.len()==ascii.len() && field.iter().zip(ascii).all(|(&a,&b)|a==u16::from(b))
}
fn whitespace(c:u16)->bool{(9..=13).contains(&c)||(28..=32).contains(&c)}
fn trim(mut f:&[u16])->&[u16]{
    while f.first().is_some_and(|&c|whitespace(c)){f=&f[1..];}
    while f.last().is_some_and(|&c|whitespace(c)){f=&f[..f.len()-1];}
    f
}
fn integer(f:&[u16])->Option<i64>{
    let (&first,rest)=f.split_first()?;
    let (negative,digits)=match first{45=>(true,rest),43=>(false,rest),_=>(false,f)};
    if digits.is_empty(){return None;}
    let mut v=0_u64;
    for &c in digits{
        if !(48..=57).contains(&c){return None;}
        v=v.checked_mul(10)?.checked_add(u64::from(c-48))?;
    }
    if negative {
        if v==1_u64<<63 {Some(i64::MIN)} else {i64::try_from(v).ok().map(|n|-n)}
    } else {i64::try_from(v).ok()}
}
fn int(f:&[u16])->Option<i32>{i32::try_from(integer(f)?).ok()}
fn nonnegative(f:&[u16],max:i64)->Option<i64>{integer(f).filter(|v|(0..=max).contains(v))}
fn positive(f:&[u16])->Option<i64>{integer(f).filter(|&v|v>0)}

// Return first-insertion UID order with last accepted aggregate value; for
// strict mode duplicates invalidate the entire local idle observation.
// Hash table stores output index+1 only, comparisons use the numeric UID.
// No untrusted hash or package attribution is involved.
fn aggregate(raw:&[u16], strict:bool, out:&mut [i64])->Option<usize>{
    if raw.len()>MAX_INPUT||out.len()<3||out.len()>3+MAX_UIDS*2||
        raw.iter().any(|&c|c>127) || (strict&&(raw.len()>STRICT_MAX||raw.last()!=Some(&10))){
        return None;
    }
    out[..3].fill(-1);
    let cap=((out.len()-3)/2).min(if strict{512}else{MAX_UIDS});
    let mut table=[0_i32;SLOTS];
    let mut count=0usize;
    let mut has_bt=false;
    for line in raw.split(|&c|c==10||c==13){
        let row=trim(line);
        if row.is_empty(){continue;}
        let mut f:[&[u16];12]=[&[];12];
        let mut len=0usize;
        for (i,part) in row.split(|&c|c==44).take(12).enumerate(){f[i]=part;len=i+1;}
        let awl=eq(f[3],b"awl");
        let bt=eq(f[3],b"bt");
        if len<5||int(f[0]).is_none()||(!awl&&!bt){
            if strict{return None;}else{continue;}
        }
        if !eq(f[2],b"l"){continue;}
        let Some(uid)=int(f[1]) else{if strict{return None;}else{continue;}};
        if awl{
            let Some(ms)=nonnegative(f[4],MAX_COUNTER).filter(|_|uid>0&&len>=6)
                else{if strict{return None;}else{continue;}};
            let mut slot=(uid as u32).wrapping_mul(0x9e3779b9) as usize & (SLOTS-1);
            let mut selected=None;
            for _ in 0..SLOTS{
                let entry=table[slot];
                if entry==0{
                    if count>=cap{return None;}
                    let i=count;
                    table[slot]=(i+1) as i32;count+=1;
                    out[3+i*2]=i64::from(uid);selected=Some(i);break;
                }
                let i=(entry-1) as usize;
                if out[3+i*2]==i64::from(uid){
                    if strict{return None;}
                    selected=Some(i);break;
                }
                slot=(slot+1)&(SLOTS-1);
            }
            out[3+selected?*2+1]=ms;
        }else if bt{
            if uid!=0||len<12{if strict{return None;}else{continue;}}
            if strict&&has_bt{return None;}
            has_bt=true;
            let battery=nonnegative(f[5],if strict{MAX_COUNTER}else{i64::MAX});
            let epoch=positive(f[9]);
            let off=nonnegative(f[10],if strict{battery?}else{i64::MAX});
            if strict&&(epoch.is_none()||off.is_none()){return None;}
            // The tolerant existing parser sets independently missing fields to
            // null on a later bt row; preserve that exact last-row behavior.
            out[0]=battery.unwrap_or(-1);out[1]=epoch.unwrap_or(-1);out[2]=off.unwrap_or(-1);
        }
    }
    if strict&&(!has_bt||count==0){return None;}
    Some(3+count*2)
}

#[no_mangle]
pub unsafe extern "C" fn n2k02_battery_aggregate(
    text:*const u16,len:usize,strict:i32,out:*mut i64,capacity:usize
)->i32{
    if text.is_null()||out.is_null()||len>MAX_INPUT||!(0..=1).contains(&strict)||
        !(3..=3+MAX_UIDS*2).contains(&capacity){return -1;}
    // SAFETY: synchronous JNI guarantees checked, live nonoverlapping buffers.
    let input=unsafe{slice::from_raw_parts(text,len)};
    let output=unsafe{slice::from_raw_parts_mut(out,capacity)};
    aggregate(input,strict==1,output).map_or(-1,|used|used as i32)
}

#[cfg(test)]
mod tests{
    use super::*;
    fn run(s:&str,strict:bool)->Option<Vec<i64>>{
        let mut out=vec![0;3+4096*2];
        let n=aggregate(&s.encode_utf16().collect::<Vec<_>>(),strict,&mut out)?;
        out.truncate(n);Some(out)
    }
    const BT:&str="9,0,l,bt,1,900000,500000,900000,500000,1800000000000,800000,500000\n";
    #[test] fn strict_parity_and_last_tolerant_duplicate(){
        let awl="9,10100,l,awl,450000,200000\n";
        assert_eq!(run(&format!("{BT}{awl}"),true),Some(vec![900000,1800000000000,800000,10100,450000]));
        assert!(run(&format!("{BT}{awl}{awl}"),true).is_none());
        assert_eq!(run(&format!("{BT}{awl}9,10100,l,awl,123,0\n"),false),Some(vec![900000,1800000000000,800000,10100,123]));
        assert!(run(awl,true).is_none());
        assert!(run(&format!("{BT}{awl}9,10100,l,wl,0,1\n"),true).is_none());
    }
    #[test] fn exact_number_bounds_order_and_malformed(){
        assert_eq!(integer(&"+0001".encode_utf16().collect::<Vec<_>>()),Some(1));
        assert_eq!(integer(&"-9223372036854775808".encode_utf16().collect::<Vec<_>>()),Some(i64::MIN));
        assert!(integer(&"9223372036854775808".encode_utf16().collect::<Vec<_>>()).is_none());
        assert_eq!(run("9,13,l,awl,3,0\n9,7,l,awl,1,0\n9,13,l,awl,7,0\n",false),Some(vec![-1,-1,-1,13,7,7,1]));
        assert_eq!(run(&format!("{BT}9,0,l,bt,0,bad,0,0,0,0,-1,0\n"),false),Some(vec![-1,-1,-1]));
        assert!(run(&format!("{BT}9,1,l,awl,١,0\n"),true).is_none());
        assert!(run(&format!("{BT}9,1,l,awl,1000000000001,0\n"),true).is_none());
        assert!(run(&"x".repeat(65537),true).is_none());
        assert!(run(BT.trim_end(),true).is_none());
    }
    #[test] fn bounded_unique_uid_table(){
        let mut s=BT.to_owned();
        for i in 1..=512 {s.push_str(&format!("9,{i},l,awl,{i},0\n"));}
        assert_eq!(run(&s,true).unwrap().len(),3+1024);
        s.push_str("9,513,l,awl,1,0\n");
        assert!(run(&s,true).is_none());
        let mut s=String::new();
        for i in 1..=4097{s.push_str(&format!("9,{i},l,awl,1,0\n"));}
        assert!(run(&s,false).is_none());
    }
}
