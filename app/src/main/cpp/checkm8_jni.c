/* JNI-обвязка checkm8: gaster.c включается напрямую (его функции static),
 * libusb-вызовы уходят в usbdevfs-шим. gaster — Apache-2.0, LICENSE сохраняем. */
#define _GNU_SOURCE 1
#include <jni.h>
#include <android/log.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdbool.h>
#include <inttypes.h>
#include <libusb-1.0/libusb.h>

#define TAG "OrchardPwn"
static JavaVM *g_vm = NULL;
static jobject g_bridge = NULL;
static jmethodID m_acquire = NULL, m_release = NULL, m_log = NULL;

static JNIEnv *bridge_env(void) {
    JNIEnv *e = NULL;
    if (g_vm && (*g_vm)->GetEnv(g_vm, (void **)&e, JNI_VERSION_1_6) == JNI_OK) return e;
    return NULL;
}
void orchard_bridge_log(const char *msg) {
    __android_log_print(ANDROID_LOG_INFO, TAG, "%s", msg);
    JNIEnv *e = bridge_env();
    if (e && g_bridge && m_log) {
        jstring s = (*e)->NewStringUTF(e, msg);
        if (s) { (*e)->CallVoidMethod(e, g_bridge, m_log, s); (*e)->DeleteLocalRef(e, s); }
        if ((*e)->ExceptionCheck(e)) (*e)->ExceptionClear(e);
    }
}
int orchard_bridge_acquire(uint16_t vid, uint16_t pid, uint32_t poll_ms) {
    JNIEnv *e = bridge_env();
    if (!e || !g_bridge || !m_acquire) return -1;
    jint fd = (*e)->CallIntMethod(e, g_bridge, m_acquire, (jint)vid, (jint)pid, (jint)poll_ms);
    if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionClear(e); return -1; }
    return (int)fd;
}
void orchard_bridge_release(void) {
    JNIEnv *e = bridge_env();
    if (e && g_bridge && m_release) {
        (*e)->CallVoidMethod(e, g_bridge, m_release);
        if ((*e)->ExceptionCheck(e)) (*e)->ExceptionClear(e);
    }
}
static void gaster_log(const char *fmt, ...) {
    char b[512]; va_list ap; va_start(ap, fmt); vsnprintf(b, sizeof(b), fmt, ap); va_end(ap);
    orchard_bridge_log(b);
}
#define printf(...) gaster_log(__VA_ARGS__)
#define puts(s)     gaster_log("%s", (s))
#define putchar(c)  gaster_log("%c", (char)(c))
#define main        gaster_cli_main
#include "gaster.c"
#undef main
#undef putchar
#undef puts
#undef printf

static int bind_bridge(JNIEnv *env, jobject bridge) {
    (*env)->GetJavaVM(env, &g_vm);
    if (g_bridge) (*env)->DeleteGlobalRef(env, g_bridge);
    g_bridge = (*env)->NewGlobalRef(env, bridge);
    jclass cls = (*env)->GetObjectClass(env, bridge);
    m_acquire = (*env)->GetMethodID(env, cls, "acquire", "(III)I");
    m_release = (*env)->GetMethodID(env, cls, "release", "()V");
    m_log     = (*env)->GetMethodID(env, cls, "log", "(Ljava/lang/String;)V");
    (*env)->DeleteLocalRef(env, cls);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    return (m_acquire && m_release && m_log) ? 0 : -1;
}

/* 1 = PWND, 0 = не вышло, <0 = ошибка обвязки */
JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_pwnDfu(JNIEnv *env, jobject thiz, jobject bridge,
        jint totalTimeoutMs, jint usbTimeoutMs, jint abortMinMs) {
    (void)thiz;
    if (bind_bridge(env, bridge) != 0) return -10;
    usb_timeout = (usbTimeoutMs > 0) ? (unsigned)usbTimeoutMs : 5u;
    usb_abort_timeout_min = (abortMinMs > 0) ? (unsigned)abortMinMs : 0u;
    if (usb_abort_timeout_min > usb_timeout) usb_abort_timeout_min = usb_timeout;
    orchard_shim_set_timeout((uint32_t)(totalTimeoutMs > 0 ? totalTimeoutMs : 60000));
    usb_handle_t h;
    init_usb_handle(&h, APPLE_VID, DFU_MODE_PID);
    bool ok = gaster_checkm8(&h);
    orchard_bridge_log(ok ? "checkm8: PWND" : "checkm8: not pwned");
    if (g_bridge) { (*env)->DeleteGlobalRef(env, g_bridge); g_bridge = NULL; }
    return ok ? 1 : 0;
}

JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_pwnReset(JNIEnv *env, jobject thiz, jobject bridge, jint totalTimeoutMs) {
    (void)thiz;
    if (bind_bridge(env, bridge) != 0) return -10;
    usb_timeout = 100u; usb_abort_timeout_min = 0u;
    orchard_shim_set_timeout((uint32_t)(totalTimeoutMs > 0 ? totalTimeoutMs : 5000));
    usb_handle_t h;
    bool ok = gaster_reset(&h);
    if (g_bridge) { (*env)->DeleteGlobalRef(env, g_bridge); g_bridge = NULL; }
    return ok ? 1 : 0;
}
