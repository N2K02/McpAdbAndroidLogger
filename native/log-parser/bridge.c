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
