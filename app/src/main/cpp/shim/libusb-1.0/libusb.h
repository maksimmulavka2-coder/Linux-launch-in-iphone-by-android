/* Минимальный libusb-совместимый слой поверх Android usbdevfs (fd от UsbDeviceConnection).
 * Реализовано ровно то подмножество API, которое использует gaster.c. */
#ifndef ORCHARD_SHIM_LIBUSB_H
#define ORCHARD_SHIM_LIBUSB_H
#include <stdint.h>
#include <stddef.h>
#include <time.h>          /* nanosleep / struct timespec для gaster.c на bionic */
#include <sys/time.h>
#include <inttypes.h>

#define LIBUSB_SUCCESS 0
#define LIBUSB_ERROR_IO -1
#define LIBUSB_ERROR_INVALID_PARAM -2
#define LIBUSB_ERROR_ACCESS -3
#define LIBUSB_ERROR_NO_DEVICE -4
#define LIBUSB_ERROR_NOT_FOUND -5
#define LIBUSB_ERROR_BUSY -6
#define LIBUSB_ERROR_TIMEOUT -7
#define LIBUSB_ERROR_OVERFLOW -8
#define LIBUSB_ERROR_PIPE -9
#define LIBUSB_ERROR_INTERRUPTED -10
#define LIBUSB_ERROR_NO_MEM -11
#define LIBUSB_ERROR_NOT_SUPPORTED -12
#define LIBUSB_ERROR_OTHER -99

#define LIBUSB_ENDPOINT_IN 0x80
#define LIBUSB_ENDPOINT_OUT 0x00
#define LIBUSB_ENDPOINT_DIR_MASK 0x80
#define LIBUSB_CONTROL_SETUP_SIZE 8

enum libusb_transfer_status {
    LIBUSB_TRANSFER_COMPLETED = 0, LIBUSB_TRANSFER_ERROR, LIBUSB_TRANSFER_TIMED_OUT,
    LIBUSB_TRANSFER_CANCELLED, LIBUSB_TRANSFER_STALL, LIBUSB_TRANSFER_NO_DEVICE, LIBUSB_TRANSFER_OVERFLOW
};

typedef struct libusb_context libusb_context;
typedef struct libusb_device_handle { int fd; } libusb_device_handle;
typedef struct libusb_transfer libusb_transfer;
typedef void (*libusb_transfer_cb_fn)(libusb_transfer *);

struct libusb_transfer {
    libusb_device_handle *dev_handle;
    libusb_transfer_cb_fn callback;
    unsigned char *buffer;
    int length, actual_length;
    enum libusb_transfer_status status;
    unsigned int timeout;
    void *user_data, *priv;
};

int  libusb_init(libusb_context **ctx);
void libusb_exit(libusb_context *ctx);
libusb_device_handle *libusb_open_device_with_vid_pid(libusb_context *ctx, uint16_t vid, uint16_t pid);
void libusb_close(libusb_device_handle *h);
int  libusb_set_configuration(libusb_device_handle *h, int config);
int  libusb_reset_device(libusb_device_handle *h);
int  libusb_control_transfer(libusb_device_handle *h, uint8_t bmRequestType, uint8_t bRequest,
                             uint16_t wValue, uint16_t wIndex, unsigned char *data,
                             uint16_t wLength, unsigned int timeout);
libusb_transfer *libusb_alloc_transfer(int iso_packets);
void libusb_free_transfer(libusb_transfer *t);
void libusb_fill_control_setup(unsigned char *buffer, uint8_t bmRequestType, uint8_t bRequest,
                               uint16_t wValue, uint16_t wIndex, uint16_t wLength);
void libusb_fill_control_transfer(libusb_transfer *t, libusb_device_handle *h, unsigned char *buffer,
                                  libusb_transfer_cb_fn cb, void *user_data, unsigned int timeout);
int  libusb_submit_transfer(libusb_transfer *t);
int  libusb_cancel_transfer(libusb_transfer *t);
int  libusb_handle_events_timeout_completed(libusb_context *ctx, struct timeval *tv, int *completed);
static inline unsigned char *libusb_control_transfer_get_data(libusb_transfer *t) {
    return t->buffer + LIBUSB_CONTROL_SETUP_SIZE;
}

/* Мост в Kotlin (реализован в checkm8_jni.c) */
int  orchard_bridge_acquire(uint16_t vid, uint16_t pid, uint32_t poll_ms);
void orchard_bridge_release(void);
void orchard_bridge_log(const char *msg);
void orchard_shim_set_timeout(uint32_t total_ms);
#endif
