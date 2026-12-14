#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/uhid.h>
#include <linux/uinput.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

static const uint8_t mouse_descriptor[] = {
    0x05, 0x01,       // Generic Desktop
    0x09, 0x02,       // Mouse
    0xa1, 0x01,       // Application
    0x09, 0x01,       // Pointer
    0xa1, 0x00,       // Physical
    0x05, 0x09,       // Buttons
    0x19, 0x01, 0x29, 0x05,
    0x15, 0x00, 0x25, 0x01,
    0x75, 0x01, 0x95, 0x05,
    0x81, 0x02,       // Five absolute button bits
    0x75, 0x03, 0x95, 0x01,
    0x81, 0x03,       // Padding
    0x05, 0x01,
    0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
    0x15, 0x81, 0x25, 0x7f,
    0x75, 0x08, 0x95, 0x03,
    0x81, 0x06,       // Relative X, Y and vertical wheel
    0xc0, 0xc0
};

static void fail(JNIEnv *env, int fd, const char *operation) {
    const int saved_errno = errno;
    if (fd >= 0) close(fd);
    char message[220];
    snprintf(message, sizeof(message), "%s: errno %d (%s)", operation, saved_errno,
             strerror(saved_errno));
    jclass error = (*env)->FindClass(env, "java/io/IOException");
    if (error != NULL) (*env)->ThrowNew(env, error, message);
}

static int send_bytes(int fd, const void *bytes, size_t length) {
    ssize_t result;
    do {
        result = write(fd, bytes, length);
    } while (result < 0 && errno == EINTR);
    if (result == (ssize_t)length) return 0;
    if (result >= 0) errno = EIO;
    return -1;
}

static int create_uhid(JNIEnv *env, const char *name, const char *port) {
    int fd = open("/dev/uhid", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) {
        fail(env, -1, "open /dev/uhid");
        return -1;
    }
    struct uhid_event event = { .type = UHID_CREATE2 };
    snprintf((char *)event.u.create2.name, sizeof(event.u.create2.name), "%s", name);
    snprintf((char *)event.u.create2.phys, sizeof(event.u.create2.phys), "%s", port);
    event.u.create2.bus = BUS_USB;
    event.u.create2.version = 1;
    event.u.create2.rd_size = sizeof(mouse_descriptor);
    memcpy(event.u.create2.rd_data, mouse_descriptor, sizeof(mouse_descriptor));
    if (send_bytes(fd, &event, sizeof(event)) == 0) return fd;
    fail(env, fd, "UHID_CREATE2");
    return -1;
}

static int create_uinput(JNIEnv *env, const char *name, const char *port) {
    const char *path = "/dev/uinput";
    const int flags = O_WRONLY | O_CLOEXEC | O_NONBLOCK;
    int fd = open(path, flags);
    if (fd < 0 && errno == ENOENT) {
        path = "/dev/input/uinput";
        fd = open(path, flags);
    }
    if (fd < 0) {
        fail(env, -1, path);
        return -1;
    }
    if (ioctl(fd, UI_SET_PHYS, port) ||
        ioctl(fd, UI_SET_EVBIT, EV_KEY) ||
        ioctl(fd, UI_SET_EVBIT, EV_REL) ||
        ioctl(fd, UI_SET_KEYBIT, BTN_LEFT) ||
        ioctl(fd, UI_SET_KEYBIT, BTN_RIGHT) ||
        ioctl(fd, UI_SET_KEYBIT, BTN_MIDDLE) ||
        ioctl(fd, UI_SET_KEYBIT, BTN_SIDE) ||
        ioctl(fd, UI_SET_KEYBIT, BTN_EXTRA) ||
        ioctl(fd, UI_SET_RELBIT, REL_X) ||
        ioctl(fd, UI_SET_RELBIT, REL_Y) ||
        ioctl(fd, UI_SET_RELBIT, REL_WHEEL)) {
        fail(env, fd, "uinput UI_SET");
        return -1;
    }
    struct uinput_setup setup = { .id = { .bustype = BUS_USB, .version = 1 } };
    snprintf(setup.name, sizeof(setup.name), "%s", name);
    if (ioctl(fd, UI_DEV_SETUP, &setup) || ioctl(fd, UI_DEV_CREATE)) {
        fail(env, fd, "uinput UI_DEV_SETUP / UI_DEV_CREATE");
        return -1;
    }
    return fd;
}

JNIEXPORT jint JNICALL
Java_vn_spenairmouse_dex_NativeMouse_create(JNIEnv *env, jobject self, jboolean uhid,
                                           jstring java_name, jstring java_port) {
    (void)self;
    const char *name = (*env)->GetStringUTFChars(env, java_name, NULL);
    if (name == NULL) return -1;
    const char *port = (*env)->GetStringUTFChars(env, java_port, NULL);
    int fd = -1;
    if (port != NULL) {
        fd = uhid ? create_uhid(env, name, port) : create_uinput(env, name, port);
        (*env)->ReleaseStringUTFChars(env, java_port, port);
    }
    (*env)->ReleaseStringUTFChars(env, java_name, name);
    return fd;
}

static int send_uhid(int fd, int x, int y, int wheel, int buttons) {
    struct uhid_event event = { .type = UHID_INPUT2 };
    event.u.input2.size = 4;
    event.u.input2.data[0] = (uint8_t)buttons;
    do {
        const int dx = x > 127 ? 127 : (x < -127 ? -127 : x);
        const int dy = y > 127 ? 127 : (y < -127 ? -127 : y);
        event.u.input2.data[1] = (uint8_t)dx;
        event.u.input2.data[2] = (uint8_t)dy;
        event.u.input2.data[3] = (uint8_t)wheel;
        if (send_bytes(fd, &event, sizeof(event)) < 0) return -1;
        x -= dx;
        y -= dy;
        wheel = 0;
    } while (x || y);
    return 0;
}

static int send_uinput(int fd, int x, int y, int wheel, int buttons, int previous) {
    const int button_codes[] = { BTN_LEFT, BTN_RIGHT, BTN_MIDDLE, BTN_SIDE, BTN_EXTRA };
    struct input_event events[sizeof(button_codes) / sizeof(button_codes[0]) + 4] = {0};
    size_t count = 0;
    for (size_t i = 0; i < sizeof(button_codes) / sizeof(button_codes[0]); ++i) {
        const int mask = 1 << i;
        if ((buttons ^ previous) & mask) {
            events[count++] = (struct input_event){
                .type = EV_KEY, .code = button_codes[i], .value = !!(buttons & mask)
            };
        }
    }
    if (x) events[count++] = (struct input_event){ .type = EV_REL, .code = REL_X, .value = x };
    if (y) events[count++] = (struct input_event){ .type = EV_REL, .code = REL_Y, .value = y };
    if (wheel) {
        events[count++] = (struct input_event){ .type = EV_REL, .code = REL_WHEEL, .value = wheel };
    }
    if (!count) return 0;
    events[count++] = (struct input_event){ .type = EV_SYN, .code = SYN_REPORT };
    return send_bytes(fd, events, count * sizeof(events[0]));
}

JNIEXPORT void JNICALL
Java_vn_spenairmouse_dex_NativeMouse_send(JNIEnv *env, jobject self, jint fd, jboolean uhid,
                                         jint x, jint y, jint wheel, jint buttons, jint previous) {
    (void)self;
    int result = uhid ? send_uhid(fd, x, y, wheel, buttons) :
                       send_uinput(fd, x, y, wheel, buttons, previous);
    if (result < 0) fail(env, -1, uhid ? "UHID_INPUT2" : "write uinput");
}

JNIEXPORT void JNICALL
Java_vn_spenairmouse_dex_NativeMouse_release(JNIEnv *env, jobject self, jint fd, jboolean uhid) {
    (void)env;
    (void)self;
    if (uhid) {
        struct uhid_event event = { .type = UHID_DESTROY };
        (void)send_bytes(fd, &event, sizeof(event));
    } else {
        (void)ioctl(fd, UI_DEV_DESTROY);
    }
    close(fd);
}
