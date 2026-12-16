#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <errno.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define NURB 8
#define NPKT 32
#define FRAMES 6
#define PKT (FRAMES * 4)

static long now_ms(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static void fill(int16_t *p, long *n, long total) {
    for (int i = 0; i < NPKT * FRAMES; i++, (*n)++) {
        double env = 1.0, fade = 24000.0;
        if (*n < fade) env = *n / fade;
        if (*n > total - fade) env = (total - *n) / fade;
        if (env < 0) env = 0;
        int16_t v = (int16_t)(100.0 * env * sin(2 * M_PI * 440.0 * *n / 48000.0));
        p[i * 2] = v; p[i * 2 + 1] = v;
    }
}

JNIEXPORT jstring JNICALL
Java_com_myflac_player_Native_tone(JNIEnv *env, jclass c, jint fd) {
    const long total = 48000 * 3;
    struct usbdevfs_urb *u[NURB];
    long n = 0, start = now_ms();
    int flying = 0, done = 0, bad = 0, err = 0;
    size_t sz = sizeof(struct usbdevfs_urb) + NPKT * sizeof(struct usbdevfs_iso_packet_desc);
    for (int i = 0; i < NURB; i++) {
        u[i] = calloc(1, sz);
        u[i]->type = USBDEVFS_URB_TYPE_ISO;
        u[i]->endpoint = 0x01;
        u[i]->flags = USBDEVFS_URB_ISO_ASAP;
        u[i]->buffer = malloc(NPKT * PKT);
        u[i]->buffer_length = NPKT * PKT;
        u[i]->number_of_packets = NPKT;
        for (int k = 0; k < NPKT; k++) u[i]->iso_frame_desc[k].length = PKT;
        fill(u[i]->buffer, &n, total);
        if (ioctl(fd, USBDEVFS_SUBMITURB, u[i]) < 0) { err = errno; break; }
        flying++;
    }
    while (flying > 0 && !err && now_ms() - start < 6000) {
        struct usbdevfs_urb *r = NULL;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &r) < 0) {
            if (errno != EAGAIN) { err = errno; break; }
            usleep(1000); continue;
        }
        flying--;
        for (int k = 0; k < NPKT; k++) {
            if (r->iso_frame_desc[k].status) bad++; else done++;
            r->iso_frame_desc[k].status = 0;
            r->iso_frame_desc[k].actual_length = 0;
        }
        if (n < total) {
            fill(r->buffer, &n, total);
            r->status = 0; r->actual_length = 0; r->error_count = 0;
            if (ioctl(fd, USBDEVFS_SUBMITURB, r) < 0) { err = errno; break; }
            flying++;
        }
    }
    for (int i = 0; i < NURB; i++) if (u[i]) ioctl(fd, USBDEVFS_DISCARDURB, u[i]);
    long t0 = now_ms();
    while (now_ms() - t0 < 300) {
        struct usbdevfs_urb *r;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &r) < 0) usleep(5000);
    }
    /* URB memory is deliberately not freed: a late completion must not touch freed memory */
    char out[200];
    snprintf(out, sizeof out, "packets ok: %d\npackets failed: %d\ntime: %ld ms\nerror: %s",
             done, bad, t0 - start, err ? strerror(err) : "none");
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT void JNICALL
Java_com_myflac_player_Native_reattach(JNIEnv *env, jclass c, jint fd) {
    for (int i = 0; i < 3; i++) {
        struct usbdevfs_ioctl cmd = { .ifno = i, .ioctl_code = USBDEVFS_CONNECT, .data = NULL };
        ioctl(fd, USBDEVFS_IOCTL, &cmd);
    }
}
