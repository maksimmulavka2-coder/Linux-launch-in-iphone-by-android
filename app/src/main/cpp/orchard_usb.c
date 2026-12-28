#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include <errno.h>

#define TAG "OrchardNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

JNIEXPORT jstring JNICALL
Java_com_orchardbridge_app_OrchardNative_nativeVersion(JNIEnv *env, jobject thiz) {
    return (*env)->NewStringUTF(env, "orchard_usb 1.8.0 (fd-bridge ready)");
}

JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_checkFd(JNIEnv *env, jobject thiz, jint fd) {
    if (fd < 0) return -1;
    int dup_fd = dup(fd);
    if (dup_fd < 0) {
        LOGI("dup(fd=%d) failed: errno=%d", fd, errno);
        return -errno;
    }
    close(dup_fd);
    LOGI("dup(fd=%d) OK — kernel USB descriptor accessible from native C", fd);
    return 0;
}
