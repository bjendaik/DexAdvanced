#include <jni.h>
#include <fcntl.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define I2C_SLAVE 0x0703
#define DDC_ADDRESS 0x37
#define VCP_BRIGHTNESS 0x10

static uint8_t checksum(uint8_t seed, const uint8_t *bytes, size_t length) {
    for (size_t i = 0; i < length; ++i) seed ^= bytes[i];
    return seed;
}

static int read_brightness(int fd) {
    uint8_t request[] = {0x51, 0x82, 0x01, VCP_BRIGHTNESS, 0};
    request[4] = checksum(0x6e, request, 4);
    if (write(fd, request, sizeof(request)) != sizeof(request)) return -1;
    usleep(45000);
    uint8_t reply[11];
    if (read(fd, reply, sizeof(reply)) != sizeof(reply) || reply[0] != 0x6e ||
        reply[1] != 0x88 || reply[2] != 0x02 || reply[3] != 0 ||
        reply[4] != VCP_BRIGHTNESS || reply[5] != 0 || checksum(0x50, reply, sizeof(reply)) != 0) return -1;
    unsigned max = (unsigned) reply[6] << 8 | reply[7];
    unsigned current = (unsigned) reply[8] << 8 | reply[9];
    return max && current <= max ? (int) ((max << 16) | current) : -1;
}

JNIEXPORT jint JNICALL Java_com_nhb_sda_DDCController_exchange(JNIEnv *env, jclass klass,
                                                                jstring node, jint raw) {
    (void) klass;
    const char *path = (*env)->GetStringUTFChars(env, node, NULL);
    if (!path) return -1;
    int fd = open(path, O_RDWR | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    (*env)->ReleaseStringUTFChars(env, node, path);
    if (fd < 0) return -1;
    int result = -1;
    if (ioctl(fd, I2C_SLAVE, DDC_ADDRESS) == 0) {
        if (raw >= 0 && raw <= 65535) {
            uint8_t write_vcp[] = {0x51, 0x84, 0x03, VCP_BRIGHTNESS,
                                   (uint8_t) (raw >> 8), (uint8_t) raw, 0};
            write_vcp[6] = checksum(0x6e, write_vcp, 6);
            if (write(fd, write_vcp, sizeof(write_vcp)) != sizeof(write_vcp)) {
                close(fd);
                return -1;
            }
            usleep(55000);
        }
        result = read_brightness(fd);
    }
    close(fd);
    return result;
}
