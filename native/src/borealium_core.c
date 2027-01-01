#include <jni.h>
#include "borealium_common.h"

JNIEXPORT jint JNICALL Java_org_aurora_borealium_api_BorealiumNative_nativeAbiVersion(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)BOREALIUM_ABI_VERSION;
}
