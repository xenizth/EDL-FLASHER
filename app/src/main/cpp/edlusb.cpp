// Thin JNI bridge: wraps the file descriptor obtained from Android's UsbDeviceConnection
// with libusb (libusb_wrap_sys_device) so bulk transfers go through libusb.
#include <jni.h>
#include <android/log.h>
#include <libusb.h>
#include <mutex>
#include <vector>
#include <cstring>
#include <cstdint>

#define TAG "edlusb"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static libusb_context *g_ctx = nullptr;
static std::mutex g_mu;

static int ensure_ctx() {
    std::lock_guard<std::mutex> lock(g_mu);
    if (g_ctx) return 0;
    // No device enumeration on Android (no /dev/bus/usb access) - we wrap an fd instead.
    libusb_set_option(nullptr, LIBUSB_OPTION_NO_DEVICE_DISCOVERY);
    int r = libusb_init(&g_ctx);
    if (r != 0) {
        LOGE("libusb_init failed: %s", libusb_error_name(r));
        g_ctx = nullptr;
    }
    return r;
}

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_edlflasher_app_usb_LibusbNative_nativeVersion(JNIEnv *env, jclass) {
    const libusb_version *v = libusb_get_version();
    char buf[64];
    snprintf(buf, sizeof(buf), "libusb %d.%d.%d.%d", v->major, v->minor, v->micro, v->nano);
    return env->NewStringUTF(buf);
}

// Returns handle (> 0) or a negative libusb error code.
JNIEXPORT jlong JNICALL
Java_com_edlflasher_app_usb_LibusbNative_nativeOpen(JNIEnv *, jclass, jint fd) {
    int r = ensure_ctx();
    if (r != 0) return r;
    libusb_device_handle *h = nullptr;
    r = libusb_wrap_sys_device(g_ctx, (intptr_t) fd, &h);
    if (r != 0) {
        LOGE("libusb_wrap_sys_device failed: %s", libusb_error_name(r));
        return r;
    }
    return (jlong) (intptr_t) h;
}

JNIEXPORT jint JNICALL
Java_com_edlflasher_app_usb_LibusbNative_nativeClaim(JNIEnv *, jclass, jlong handle, jint iface) {
    auto *h = (libusb_device_handle *) (intptr_t) handle;
    return libusb_claim_interface(h, iface);
}

// Returns number of bytes transferred (>= 0) or a negative libusb error code.
// A timeout that already moved some bytes returns the byte count.
JNIEXPORT jint JNICALL
Java_com_edlflasher_app_usb_LibusbNative_nativeBulk(JNIEnv *env, jclass, jlong handle, jint ep,
                                                    jbyteArray buf, jint off, jint len,
                                                    jint timeout) {
    auto *h = (libusb_device_handle *) (intptr_t) handle;
    std::vector<uint8_t> tmp((size_t) (len > 0 ? len : 1));
    const bool isIn = (ep & 0x80) != 0;
    if (!isIn && len > 0) {
        env->GetByteArrayRegion(buf, off, len, reinterpret_cast<jbyte *>(tmp.data()));
    }
    int transferred = 0;
    int r = libusb_bulk_transfer(h, (unsigned char) ep, tmp.data(), len, &transferred,
                                 (unsigned int) timeout);
    if (isIn && transferred > 0) {
        env->SetByteArrayRegion(buf, off, transferred, reinterpret_cast<jbyte *>(tmp.data()));
    }
    if (transferred > 0) return transferred;
    if (r == 0) return 0;
    return r;
}

JNIEXPORT void JNICALL
Java_com_edlflasher_app_usb_LibusbNative_nativeClose(JNIEnv *, jclass, jlong handle, jint iface) {
    auto *h = (libusb_device_handle *) (intptr_t) handle;
    if (!h) return;
    libusb_release_interface(h, iface);
    libusb_close(h);
}

}
