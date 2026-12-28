#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include <errno.h>
#include <string.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

#define TAG "OrchardNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// Стандартные коды запросов USB DFU 1.1
#define DFU_DNLOAD     0x01
#define DFU_UPLOAD     0x02
#define DFU_GETSTATUS  0x03
#define DFU_CLRSTATUS  0x04
#define DFU_GETSTATE   0x05
#define DFU_ABORT      0x06

static int usb_ctrl(int fd, uint8_t req_type, uint8_t req,
                    uint16_t value, uint16_t index,
                    void *data, uint16_t len, uint32_t timeout_ms) {
    struct usbdevfs_ctrltransfer ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.bRequestType = req_type;
    ctrl.bRequest = req;
    ctrl.wValue = value;
    ctrl.wIndex = index;
    ctrl.wLength = len;
    ctrl.timeout = timeout_ms;
    ctrl.data = data;

    int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    if (rc < 0) {
        int err = errno;
        LOGE("USBDEVFS_CONTROL failed req=0x%02x val=0x%04x idx=0x%04x len=%u errno=%d",
             req, value, index, len, err);
        return -err;
    }
    return rc;
}

JNIEXPORT jstring JNICALL
Java_com_orchardbridge_app_OrchardNative_nativeVersion(JNIEnv *env, jobject thiz) {
    return (*env)->NewStringUTF(env, "orchard_usb 1.9.0 (usbdevfs DFU transport)");
}

JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_checkFd(JNIEnv *env, jobject thiz, jint fd) {
    if (fd < 0) return -1;
    int dup_fd = dup(fd);
    if (dup_fd < 0) {
        LOGE("dup(fd=%d) failed: errno=%d", fd, errno);
        return -errno;
    }
    close(dup_fd);
    LOGI("dup(fd=%d) OK", fd);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_claimInterface(JNIEnv *env, jobject thiz, jint fd, jint intf) {
    if (fd < 0) return -EINVAL;
    unsigned int iface = (unsigned int) intf;
    if (ioctl(fd, USBDEVFS_CLAIMINTERFACE, &iface) < 0) {
        int err = errno;
        LOGE("claimInterface(%d) failed: errno=%d", intf, err);
        return -err;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_releaseInterface(JNIEnv *env, jobject thiz, jint fd, jint intf) {
    if (fd < 0) return -EINVAL;
    unsigned int iface = (unsigned int) intf;
    if (ioctl(fd, USBDEVFS_RELEASEINTERFACE, &iface) < 0) {
        return -errno;
    }
    return 0;
}

/**
 * Произвольный USB control transfer поверх Android UsbDeviceConnection fd.
 * Положительный возврат — число переданных байт, отрицательный — (-errno).
 */
JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_controlTransfer(
        JNIEnv *env, jobject thiz,
        jint fd, jint reqType, jint request,
        jint value, jint index, jbyteArray buffer,
        jint length, jint timeoutMs) {
    if (fd < 0 || length < 0 || length > 65535) return -EINVAL;

    jbyte *ptr = NULL;
    if (buffer != NULL && length > 0) {
        ptr = (*env)->GetByteArrayElements(env, buffer, NULL);
        if (ptr == NULL) return -ENOMEM;
    }

    int rc = usb_ctrl(
            fd,
            (uint8_t) reqType,
            (uint8_t) request,
            (uint16_t) value,
            (uint16_t) index,
            ptr,
            (uint16_t) length,
            (uint32_t) (timeoutMs > 0 ? timeoutMs : 1500)
    );

    if (ptr != NULL) {
        // Для IN-запросов (бит 7 = 1) копируем данные обратно в Java-массив
        jint mode = ((reqType & 0x80) != 0 && rc >= 0) ? 0 : JNI_ABORT;
        (*env)->ReleaseByteArrayElements(env, buffer, ptr, mode);
    }
    return rc;
}

/**
 * DFU_GETSTATUS (0xA1, 0x03). Возвращает 6 байт в out6 или отрицательный -errno.
 */
JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_dfuGetStatus(
        JNIEnv *env, jobject thiz, jint fd, jint intf, jbyteArray out6, jint timeoutMs) {
    if (fd < 0 || out6 == NULL || (*env)->GetArrayLength(env, out6) < 6) return -EINVAL;
    unsigned char buf[6] = {0};
    int rc = usb_ctrl(fd, 0xA1, DFU_GETSTATUS, 0, (uint16_t) intf, buf, 6,
                      (uint32_t) (timeoutMs > 0 ? timeoutMs : 1500));
    if (rc == 6) {
        (*env)->SetByteArrayRegion(env, out6, 0, 6, (const jbyte *) buf);
    }
    return rc;
}

/**
 * DFU_CLRSTATUS (0x21, 0x04) — сброс ошибки DFU.
 */
JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_dfuClearStatus(
        JNIEnv *env, jobject thiz, jint fd, jint intf, jint timeoutMs) {
    if (fd < 0) return -EINVAL;
    return usb_ctrl(fd, 0x21, DFU_CLRSTATUS, 0, (uint16_t) intf, NULL, 0,
                    (uint32_t) (timeoutMs > 0 ? timeoutMs : 1500));
}

/**
 * DFU_ABORT (0x21, 0x06) — возврат в dfuIDLE.
 */
JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_dfuAbort(
        JNIEnv *env, jobject thiz, jint fd, jint intf, jint timeoutMs) {
    if (fd < 0) return -EINVAL;
    return usb_ctrl(fd, 0x21, DFU_ABORT, 0, (uint16_t) intf, NULL, 0,
                    (uint32_t) (timeoutMs > 0 ? timeoutMs : 1500));
}

/**
 * DFU_DNLOAD (0x21, 0x01) — отправка одного блока (обычно до 0x800 байт) по wBlockNum.
 * Для завершения передачи вызывается с length = 0 и data = NULL.
 */
JNIEXPORT jint JNICALL
Java_com_orchardbridge_app_OrchardNative_dfuDnload(
        JNIEnv *env, jobject thiz, jint fd, jint intf, jint blockNum,
        jbyteArray data, jint length, jint timeoutMs) {
    if (fd < 0 || length < 0 || length > 0x1000) return -EINVAL;
    jbyte *ptr = NULL;
    if (data != NULL && length > 0) {
        ptr = (*env)->GetByteArrayElements(env, data, NULL);
        if (ptr == NULL) return -ENOMEM;
    }
    int rc = usb_ctrl(fd, 0x21, DFU_DNLOAD, (uint16_t) blockNum, (uint16_t) intf,
                      ptr, (uint16_t) length, (uint32_t) (timeoutMs > 0 ? timeoutMs : 3000));
    if (ptr != NULL) {
        (*env)->ReleaseByteArrayElements(env, data, ptr, JNI_ABORT);
    }
    return rc;
}
