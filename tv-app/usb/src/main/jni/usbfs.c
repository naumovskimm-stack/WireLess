// Thin layer over Linux usbfs: submit, reap and cancel URBs on the file
// descriptor of an opened UsbDeviceConnection. Each URB and its buffer live in
// one native block, so the kernel never writes into Java memory.
#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/ioctl.h>

#define FN(name) Java_wireless_usb_android_Usbfs_##name

// The urb comes last because it ends in a (here empty) array; the buffer follows the struct.
struct request {
    int size;
    struct usbdevfs_urb urb;
};

static unsigned char *data_of(struct request *r) {
    return (unsigned char *)(r + 1);
}

static struct request *from_handle(jlong handle) {
    return (struct request *)(uintptr_t)handle;
}

static void put(JNIEnv *env, jintArray out, int index, int value) {
    jint v = value;
    (*env)->SetIntArrayRegion(env, out, index, 1, &v);
}

// Returns a handle, or 0 with out[0] = errno. A handle may be negative (tagged pointers).
JNIEXPORT jlong JNICALL FN(submit)(JNIEnv *env, jobject self, jint fd, jint type, jint endpoint,
                                   jint flags, jbyteArray buffer, jintArray out) {
    (void)self;
    int size = (*env)->GetArrayLength(env, buffer);
    struct request *r = calloc(1, sizeof(*r) + (size_t)size);
    if (!r) {
        put(env, out, 0, ENOMEM);
        return 0;
    }
    (*env)->GetByteArrayRegion(env, buffer, 0, size, (jbyte *)data_of(r));
    r->size = size;
    r->urb.type = (unsigned char)type;
    r->urb.endpoint = (unsigned char)endpoint;
    r->urb.flags = (unsigned int)flags;
    r->urb.buffer = data_of(r);
    r->urb.buffer_length = size;
    r->urb.usercontext = r;
    if (ioctl(fd, USBDEVFS_SUBMITURB, &r->urb) < 0) {
        put(env, out, 0, errno);
        free(r);
        return 0;
    }
    return (jlong)(uintptr_t)r;
}

// Waits up to timeoutMs. Returns a finished handle with out = {0, status, actual},
// or 0 with out[0] = errno (EAGAIN: nothing yet, ENODEV: device gone).
JNIEXPORT jlong JNICALL FN(reap)(JNIEnv *env, jobject self, jint fd, jint timeoutMs, jintArray out) {
    (void)self;
    struct pollfd p = {.fd = fd, .events = POLLOUT};
    poll(&p, 1, timeoutMs);
    struct usbdevfs_urb *urb = NULL;
    if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &urb) < 0) {
        int error = errno;
        if (error == EAGAIN && (p.revents & (POLLERR | POLLHUP | POLLNVAL))) error = ENODEV;
        put(env, out, 0, error);
        return 0;
    }
    put(env, out, 0, 0);
    put(env, out, 1, urb->status);
    put(env, out, 2, urb->actual_length);
    return (jlong)(uintptr_t)urb->usercontext;
}

// Copies the buffer of a reaped request and frees it.
JNIEXPORT jbyteArray JNICALL FN(take)(JNIEnv *env, jobject self, jlong handle) {
    (void)self;
    struct request *r = from_handle(handle);
    jbyteArray result = (*env)->NewByteArray(env, r->size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, r->size, (jbyte *)data_of(r));
    free(r);
    return result;
}

JNIEXPORT void JNICALL FN(free)(JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    free(from_handle(handle));
}

JNIEXPORT jint JNICALL FN(discard)(JNIEnv *env, jobject self, jint fd, jlong handle) {
    (void)env;
    (void)self;
    return ioctl(fd, USBDEVFS_DISCARDURB, &from_handle(handle)->urb) < 0 ? errno : 0;
}

JNIEXPORT jint JNICALL FN(clearHalt)(JNIEnv *env, jobject self, jint fd, jint endpoint) {
    (void)env;
    (void)self;
    unsigned int ep = (unsigned int)endpoint;
    return ioctl(fd, USBDEVFS_CLEAR_HALT, &ep) < 0 ? errno : 0;
}

// The kernel's speed number, which is also the one USB/IP uses.
JNIEXPORT jint JNICALL FN(speed)(JNIEnv *env, jobject self, jint fd) {
    (void)env;
    (void)self;
#ifdef USBDEVFS_GET_SPEED
    int speed = ioctl(fd, USBDEVFS_GET_SPEED);
#else
    int speed = -1;
#endif
    return speed > 0 ? speed : 2;
}
