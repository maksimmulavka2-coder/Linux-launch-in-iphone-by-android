#define _GNU_SOURCE 1
/* libusb -> usbdevfs. Семантика как в libusb/os/linux_usbfs.c:
 * control URB: buffer = setup(8)+data, buffer_length = 8+wLength,
 * urb.actual_length = только data-stage; -EPIPE => STALL, -ENOENT => CANCELLED. */
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <stdarg.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>
#include <linux/usbdevice_fs.h>
#include <libusb-1.0/libusb.h>

static int g_fd = -1, g_abort = 0;
static uint64_t g_deadline = 0;
static libusb_device_handle g_handle;
static libusb_transfer *g_pending = NULL;

static uint64_t now_ms(void) {
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000L);
}
static void logf_(const char *fmt, ...) {
    char buf[512]; va_list ap; va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap); va_end(ap);
    orchard_bridge_log(buf);
}
void orchard_shim_set_timeout(uint32_t ms) { g_deadline = ms ? now_ms() + ms : 0; g_abort = 0; }
static int expired(void) {
    if (g_abort) return 1;
    if (g_deadline && now_ms() > g_deadline) { g_abort = 1; logf_("shim: deadline reached"); return 1; }
    return 0;
}
int libusb_init(libusb_context **ctx) { (void)ctx; return expired() ? LIBUSB_ERROR_OTHER : LIBUSB_SUCCESS; }
void libusb_exit(libusb_context *ctx) { (void)ctx; }

libusb_device_handle *libusb_open_device_with_vid_pid(libusb_context *ctx, uint16_t vid, uint16_t pid) {
    (void)ctx;
    if (expired()) return NULL;
    int fd = orchard_bridge_acquire(vid, pid, 400);
    if (fd < 0) return NULL;
    g_fd = fd; g_handle.fd = fd;
    logf_("shim: acquired fd=%d for %04x:%04x", fd, vid, pid);
    return &g_handle;
}
void libusb_close(libusb_device_handle *h) { (void)h; g_pending = NULL; g_fd = -1; orchard_bridge_release(); }
int libusb_set_configuration(libusb_device_handle *h, int config) { (void)h;(void)config; return LIBUSB_SUCCESS; }
int libusb_reset_device(libusb_device_handle *h) {
    (void)h;
    if (g_fd < 0) return LIBUSB_ERROR_NO_DEVICE;
    if (ioctl(g_fd, USBDEVFS_RESET, 0) < 0) logf_("shim: USBDEVFS_RESET errno=%d", errno);
    else logf_("shim: USBDEVFS_RESET ok");
    return LIBUSB_SUCCESS;
}
static int map_errno(int e) {
    switch (e) {
        case EPIPE: return LIBUSB_ERROR_PIPE;
        case ENODEV: case ESHUTDOWN: return LIBUSB_ERROR_NO_DEVICE;
        case ETIMEDOUT: return LIBUSB_ERROR_TIMEOUT;
        case ENOMEM: return LIBUSB_ERROR_NO_MEM;
        case EACCES: case EPERM: return LIBUSB_ERROR_ACCESS;
        default: return LIBUSB_ERROR_IO;
    }
}
int libusb_control_transfer(libusb_device_handle *h, uint8_t rt, uint8_t req, uint16_t val,
                            uint16_t idx, unsigned char *data, uint16_t len, unsigned int timeout) {
    (void)h;
    if (g_fd < 0) return LIBUSB_ERROR_NO_DEVICE;
    struct usbdevfs_ctrltransfer c; memset(&c, 0, sizeof(c));
    c.bRequestType = rt; c.bRequest = req; c.wValue = val; c.wIndex = idx;
    c.wLength = len; c.timeout = timeout ? timeout : 1; c.data = data;
    int r = ioctl(g_fd, USBDEVFS_CONTROL, &c);
    if (r < 0) {
        int e = errno;
        if (e != EPIPE && e != ETIMEDOUT) logf_("shim: ctrl rt=%02x req=%02x errno=%d", rt, req, e);
        return map_errno(e);
    }
    return r;
}
libusb_transfer *libusb_alloc_transfer(int iso) {
    (void)iso;
    libusb_transfer *t = (libusb_transfer *)calloc(1, sizeof(*t));
    if (t) t->priv = calloc(1, sizeof(struct usbdevfs_urb));
    return t;
}
void libusb_free_transfer(libusb_transfer *t) { if (!t) return; if (t->priv) free(t->priv); free(t); }
void libusb_fill_control_setup(unsigned char *b, uint8_t rt, uint8_t req, uint16_t val, uint16_t idx, uint16_t len) {
    b[0]=rt; b[1]=req;
    b[2]=(unsigned char)(val&0xff); b[3]=(unsigned char)(val>>8);
    b[4]=(unsigned char)(idx&0xff); b[5]=(unsigned char)(idx>>8);
    b[6]=(unsigned char)(len&0xff); b[7]=(unsigned char)(len>>8);
}
void libusb_fill_control_transfer(libusb_transfer *t, libusb_device_handle *h, unsigned char *buf,
                                  libusb_transfer_cb_fn cb, void *ud, unsigned int timeout) {
    uint16_t wLength = (uint16_t)(buf[6] | (buf[7] << 8));
    t->dev_handle=h; t->buffer=buf; t->length=LIBUSB_CONTROL_SETUP_SIZE+(int)wLength;
    t->callback=cb; t->user_data=ud; t->timeout=timeout;
    t->actual_length=0; t->status=LIBUSB_TRANSFER_ERROR;
}
int libusb_submit_transfer(libusb_transfer *t) {
    if (g_fd < 0) return LIBUSB_ERROR_NO_DEVICE;
    if (g_pending) return LIBUSB_ERROR_BUSY;
    struct usbdevfs_urb *u = (struct usbdevfs_urb *)t->priv;
    memset(u, 0, sizeof(*u));
    u->type=USBDEVFS_URB_TYPE_CONTROL; u->endpoint=0;
    u->buffer=t->buffer; u->buffer_length=t->length; u->usercontext=t;
    if (ioctl(g_fd, USBDEVFS_SUBMITURB, u) < 0) { int e=errno; logf_("shim: SUBMITURB errno=%d", e); return map_errno(e); }
    g_pending = t;
    return LIBUSB_SUCCESS;
}
int libusb_cancel_transfer(libusb_transfer *t) {
    if (g_fd < 0 || !g_pending) return LIBUSB_ERROR_NOT_FOUND;
    struct usbdevfs_urb *u = (struct usbdevfs_urb *)t->priv;
    if (ioctl(g_fd, USBDEVFS_DISCARDURB, u) < 0 && errno != EINVAL && errno != ENODEV)
        logf_("shim: DISCARDURB errno=%d", errno);
    return LIBUSB_SUCCESS;
}
static enum libusb_transfer_status urb_status(int s) {
    switch (s) {
        case 0: return LIBUSB_TRANSFER_COMPLETED;
        case -ENOENT: case -ECONNRESET: return LIBUSB_TRANSFER_CANCELLED;
        case -EPIPE: return LIBUSB_TRANSFER_STALL;
        case -ENODEV: case -ESHUTDOWN: return LIBUSB_TRANSFER_NO_DEVICE;
        case -EOVERFLOW: return LIBUSB_TRANSFER_OVERFLOW;
        default: return LIBUSB_TRANSFER_ERROR;
    }
}
int libusb_handle_events_timeout_completed(libusb_context *ctx, struct timeval *tv, int *completed) {
    (void)ctx; (void)completed; /* gaster читает completed через callback */
    if (!g_pending || g_fd < 0) return LIBUSB_SUCCESS;
    uint64_t end = now_ms() + (tv ? (uint64_t)tv->tv_sec*1000ULL + (uint64_t)tv->tv_usec/1000ULL : 0ULL);
    for (;;) {
        struct usbdevfs_urb *u = NULL;
        if (ioctl(g_fd, USBDEVFS_REAPURBNDELAY, &u) == 0 && u) {
            libusb_transfer *t = (libusb_transfer *)u->usercontext;
            g_pending = NULL;
            if (t) {
                t->actual_length = (int)u->actual_length;
                t->status = urb_status((int)u->status);
                if (t->callback) t->callback(t);
            }
            return LIBUSB_SUCCESS;
        }
        if (errno == ENODEV) { g_pending = NULL; return LIBUSB_ERROR_NO_DEVICE; }
        if (errno != EAGAIN) { logf_("shim: REAPURBNDELAY errno=%d", errno); g_pending=NULL; return LIBUSB_ERROR_IO; }
        if (now_ms() >= end) return LIBUSB_SUCCESS; /* истёк tv -> gaster вызовет cancel */
        struct timespec sl = { 0, 200000L }; nanosleep(&sl, NULL);
    }
}
