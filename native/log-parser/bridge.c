/* Small JNI boundary only. All tokenization and bounds checks are in safe Rust. */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <stddef.h>

#define MAX_UNITS (4 * 1024 * 1024)
#define MAX_ROWS 8192
#define STRIDE 15
extern int32_t n2k02_log_count_utf16(const uint16_t *input, size_t length);
extern int32_t n2k02_log_scan_utf16(const uint16_t *input, size_t length,
                                   int32_t *output, size_t capacity);
_Static_assert(sizeof(jchar) == sizeof(uint16_t), "Unexpected JNI jchar");
_Static_assert(sizeof(jint) == sizeof(int32_t), "Unexpected JNI jint");

JNIEXPORT jintArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_scan(JNIEnv *env,
                                                                         jclass clazz,
                                                                         jstring text) {
    (void)clazz;
    if (text == NULL) return NULL;
    jsize length = (*env)->GetStringLength(env, text);
    if (length < 0 || length > MAX_UNITS) return NULL;
    const jchar *units = (*env)->GetStringChars(env, text, NULL);
    if (units == NULL) return NULL;
    int32_t rows = n2k02_log_count_utf16((const uint16_t *)units, (size_t)length);
    if (rows <= 0 || rows > MAX_ROWS) {
        (*env)->ReleaseStringChars(env, text, units);
        return NULL;
    }
    const size_t capacity = (size_t)rows * STRIDE;
    int32_t *offsets = calloc(capacity, sizeof(int32_t));
    if (offsets == NULL) {
        (*env)->ReleaseStringChars(env, text, units);
        return NULL;
    }
    int32_t count = n2k02_log_scan_utf16((const uint16_t *)units, (size_t)length, offsets, capacity);
    (*env)->ReleaseStringChars(env, text, units);
    if (count < 0 || (size_t)count != capacity || count % STRIDE != 0) {
        free(offsets);
        return NULL;
    }
    jintArray result = (*env)->NewIntArray(env, (jsize)count);
    if (result != NULL) (*env)->SetIntArrayRegion(env, result, 0, (jsize)count, (const jint *)offsets);
    free(offsets);
    return result;
}

extern int32_t n2k02_learn_noise(const int32_t*,size_t,const int32_t*,size_t,int32_t,int32_t*,size_t);
JNIEXPORT jintArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_learnNoiseNative(JNIEnv *env,jclass clazz,jintArray rows,jintArray shapes,jint today) {
    (void)clazz;
    if(!rows||!shapes||today<0)return NULL;
    jsize n=(*env)->GetArrayLength(env,rows),m=(*env)->GetArrayLength(env,shapes);
    if(n<0||m<0||n>900||n%3!=0||m>512)return NULL;
    jint old[900], seen[512], out[900];
    (*env)->GetIntArrayRegion(env,rows,0,n,old);(*env)->GetIntArrayRegion(env,shapes,0,m,seen);
    if((*env)->ExceptionCheck(env))return NULL;
    jint count=n2k02_learn_noise(old,(size_t)n,seen,(size_t)m,today,out,900);
    if(count<0||count>900||count%3!=0)return NULL;
    jintArray result=(*env)->NewIntArray(env,count);
    if(result)(*env)->SetIntArrayRegion(env,result,0,count,out);
    return result;
}

extern int32_t n2k02_incident_due(const int64_t*,size_t,int64_t,int64_t,int64_t,int32_t*,size_t);
JNIEXPORT jintArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_incidentDueNative(JNIEnv *env,jclass clazz,jlongArray rows,jlong wall,jlong elapsed,jlong boot){
    (void)clazz;
    if(!rows)return NULL;
    jsize n=(*env)->GetArrayLength(env,rows);
    if(n<0||n>192||n%3!=0)return NULL;
    jlong values[192];jint out[64];
    (*env)->GetLongArrayRegion(env,rows,0,n,values);
    if((*env)->ExceptionCheck(env))return NULL;
    if(n2k02_incident_due((const int64_t*)values,(size_t)n,(int64_t)wall,(int64_t)elapsed,(int64_t)boot,out,(size_t)n/3)!=0)return NULL;
    jintArray result=(*env)->NewIntArray(env,n/3);
    if(result)(*env)->SetIntArrayRegion(env,result,0,n/3,out);
    return result;
}

extern int32_t n2k02_crash_triage(const int32_t*,size_t,const int64_t*,size_t,int64_t*,size_t);
JNIEXPORT jlongArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_crashTriageNative(
    JNIEnv *env,jclass clazz,jintArray keys,jlongArray times,jint limit) {
    (void)clazz;
    if (!keys || !times || limit < 1 || limit > 50) return NULL;
    jsize n = (*env)->GetArrayLength(env,times);
    if (n < 0 || n > 200 || (*env)->GetArrayLength(env,keys) != n*2) return NULL;
    jint ids[400]; jlong values[200], out[400];
    (*env)->GetIntArrayRegion(env,keys,0,n*2,ids);
    (*env)->GetLongArrayRegion(env,times,0,n,values);
    if ((*env)->ExceptionCheck(env)) return NULL;
    jint count = n2k02_crash_triage(ids,(size_t)n,values,(size_t)limit,out,(size_t)limit*8);
    if (count < 0 || count > limit*8 || count % 8 != 0) return NULL;
    jlongArray result=(*env)->NewLongArray(env,count);
    if (result) (*env)->SetLongArrayRegion(env,result,0,count,out);
    return result;
}

extern int32_t n2k02_health_flags(const int64_t*,size_t);
JNIEXPORT jint JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_healthFlagsNative(
    JNIEnv *env,jclass clazz,jlongArray values) {
    (void)clazz;
    if(!values||(*env)->GetArrayLength(env,values)!=10)return -1;
    jlong input[10];
    (*env)->GetLongArrayRegion(env,values,0,10,input);
    if((*env)->ExceptionCheck(env))return -1;
    return n2k02_health_flags((const int64_t*)input,10);
}

#define CONTEXT_MAX_ROWS 2000
_Static_assert(sizeof(jlong) == sizeof(int64_t), "Unexpected JNI jlong");
extern int32_t n2k02_incident_context(const int32_t*,const int64_t*,size_t,int32_t*,size_t);
JNIEXPORT jintArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_incidentContextNative(
    JNIEnv *env,jclass clazz,jintArray keys,jlongArray times) {
    (void)clazz;
    if (!keys || !times) return NULL;
    jsize n=(*env)->GetArrayLength(env,times);
    if(n<0 || n>CONTEXT_MAX_ROWS || (*env)->GetArrayLength(env,keys)!=2*n) return NULL;
    jint k[CONTEXT_MAX_ROWS*2], out[CONTEXT_MAX_ROWS*2];
    jlong t[CONTEXT_MAX_ROWS];
    (*env)->GetIntArrayRegion(env,keys,0,2*n,k);
    (*env)->GetLongArrayRegion(env,times,0,n,t);
    if((*env)->ExceptionCheck(env)) return NULL;
    if(n2k02_incident_context((const int32_t*)k,(const int64_t*)t,(size_t)n,
                              (int32_t*)out,(size_t)n*2)!=0) return NULL;
    jintArray result=(*env)->NewIntArray(env,2*n);
    if(result) (*env)->SetIntArrayRegion(env,result,0,2*n,out);
    return result;
}

#define BATTERY_MAX_UNITS 524288
#define BATTERY_MAX_UIDS 4096
extern int32_t n2k02_battery_aggregate(const uint16_t*,size_t,int32_t,int64_t*,size_t);
JNIEXPORT jlongArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_batteryAggregateNative(
    JNIEnv *env,jclass clazz,jstring text,jint strict) {
    (void)clazz;
    if(!text || strict<0 || strict>1)return NULL;
    jsize n=(*env)->GetStringLength(env,text);
    if(n<0 || n>BATTERY_MAX_UNITS || (strict && n>65536))return NULL;
    const jchar *units=(*env)->GetStringChars(env,text,NULL);
    if(!units)return NULL;
    const size_t cap=3+(strict?512:BATTERY_MAX_UIDS)*2;
    int64_t *out=malloc(cap*sizeof(int64_t));
    if(!out){(*env)->ReleaseStringChars(env,text,units);return NULL;}
    int32_t count=n2k02_battery_aggregate((const uint16_t*)units,(size_t)n,strict,out,cap);
    (*env)->ReleaseStringChars(env,text,units);
    if(count<3||(size_t)count>cap||(count-3)%2!=0){free(out);return NULL;}
    jlongArray result=(*env)->NewLongArray(env,count);
    if(result)(*env)->SetLongArrayRegion(env,result,0,count,(const jlong*)out);
    free(out);
    return result;
}

extern int32_t n2k02_pressure_reduce(const int64_t*,size_t,int64_t*,size_t);
JNIEXPORT jlongArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_pressureReduceNative(
    JNIEnv *env,jclass clazz,jlongArray rows) {
    (void)clazz;
    if(!rows)return NULL;
    jsize n=(*env)->GetArrayLength(env,rows);
    if(n<0||n>400||n%4!=0)return NULL;
    jlong values[400],out[30];
    (*env)->GetLongArrayRegion(env,rows,0,n,values);
    if((*env)->ExceptionCheck(env))return NULL;
    jint count=n2k02_pressure_reduce((const int64_t*)values,(size_t)n,(int64_t*)out,30);
    if(count<0||count>30||count%5!=0)return NULL;
    jlongArray result=(*env)->NewLongArray(env,count);
    if(result)(*env)->SetLongArrayRegion(env,result,0,count,out);
    return result;
}

extern int32_t n2k02_thermal_peaks(const int64_t*,size_t,int64_t*);
JNIEXPORT jlongArray JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_thermalPeaksNative(
    JNIEnv *env,jclass clazz,jlongArray rows) {
    (void)clazz;
    if(!rows)return NULL;
    jsize n=(*env)->GetArrayLength(env,rows);
    if(n<=0||n>4096||n%2!=0)return NULL;
    jlong values[4096],out[4];
    (*env)->GetLongArrayRegion(env,rows,0,n,values);
    if((*env)->ExceptionCheck(env))return NULL;
    if(n2k02_thermal_peaks((const int64_t*)values,(size_t)n,(int64_t*)out)!=0)return NULL;
    jlongArray result=(*env)->NewLongArray(env,4);
    if(result)(*env)->SetLongArrayRegion(env,result,0,4,out);
    return result;
}

extern int32_t n2k02_frame_trend(const int64_t*,size_t,int64_t);
JNIEXPORT jint JNICALL Java_dev_n2k02_mcplogger_core_NativeLogRows_frameTrendNative(
    JNIEnv *env,jclass clazz,jlongArray rows,jlong budget) {
    (void)clazz;
    if(!rows || (*env)->GetArrayLength(env,rows)!=180)return -1;
    jlong values[180];
    (*env)->GetLongArrayRegion(env,rows,0,180,values);
    if((*env)->ExceptionCheck(env))return -1;
    return n2k02_frame_trend((const int64_t*)values,180,(int64_t)budget);
}
