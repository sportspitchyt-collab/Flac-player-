/* Isochronous PCM streamer: stereo, 32-bit slots, high-speed USB (8000 packets/s), synchronous endpoint 0x01 */
#ifndef HOST_TEST
#include <jni.h>
#endif
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <pthread.h>
#include <poll.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifdef HOST_TEST
int fake_ioctl(int fd, unsigned long req, void *arg);
#define IOCTL fake_ioctl
#else
#define IOCTL ioctl
#endif

#define NURB 16
#define NPKT 16
#define MAXF 48
#define FB 8

struct slot { struct usbdevfs_urb *urb; int real; int gen; int busy; };
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_t th;
static int running, stopping, paused, failed, fd_, rate_, gen;
static volatile int under;
static int32_t *ring; static int cap, head, count, inflight;
static int64_t played;
static long acc;
static struct slot slots[NURB];

static int submit(struct slot *s) {
    struct usbdevfs_urb *u = s->urb;
    int frames = 0;
    for (int k = 0; k < NPKT; k++) {
        acc += rate_;
        int f = acc / 8000; acc %= 8000;
        u->iso_frame_desc[k].length = f * FB;
        u->iso_frame_desc[k].actual_length = 0;
        u->iso_frame_desc[k].status = 0;
        frames += f;
    }
    int32_t *out = u->buffer;
    pthread_mutex_lock(&mu);
    int take = paused ? 0 : (count < frames ? count : frames);
    for (int i = 0; i < take; i++) {
        out[2 * i] = ring[2 * head]; out[2 * i + 1] = ring[2 * head + 1];
        head = (head + 1) % cap;
    }
    if (!paused && take < frames) under++;
    count -= take; inflight += take;
    s->real = take; s->gen = gen;
    pthread_mutex_unlock(&mu);
    memset(out + 2 * take, 0, (size_t)(frames - take) * FB);
    u->buffer_length = frames * FB;
    u->status = 0; u->actual_length = 0; u->error_count = 0;
    if (IOCTL(fd_, USBDEVFS_SUBMITURB, u) < 0) return -1;
    s->busy = 1;
    return 0;
}

static void *loop(void *x) {
    setpriority(PRIO_PROCESS, (id_t)syscall(SYS_gettid), -19);
    for (int i = 0; i < NURB; i++) if (submit(&slots[i]) < 0) { failed = errno ? errno : 1; break; }
    int idle = 0;
    while (!stopping && !failed) {
        struct usbdevfs_urb *r = NULL;
        if (IOCTL(fd_, USBDEVFS_REAPURBNDELAY, &r) < 0) {
            if (errno != EAGAIN) { failed = errno; break; }
            if (++idle > 400) { failed = ETIMEDOUT; break; }
            struct pollfd pf = { fd_, POLLOUT, 0 }; poll(&pf, 1, 3); continue;
        }
        idle = 0;
        struct slot *s = r->usercontext;
        s->busy = 0;
        pthread_mutex_lock(&mu);
        if (s->gen == gen) { inflight -= s->real; played += s->real; }
        pthread_mutex_unlock(&mu);
        if (submit(s) < 0) failed = errno ? errno : 1;
    }
    for (int i = 0; i < NURB; i++) if (slots[i].busy) IOCTL(fd_, USBDEVFS_DISCARDURB, slots[i].urb);
    for (int t = 0; t < 100; t++) {
        int left = 0;
        struct usbdevfs_urb *r = NULL;
        while (IOCTL(fd_, USBDEVFS_REAPURBNDELAY, &r) == 0) ((struct slot *)r->usercontext)->busy = 0;
        for (int i = 0; i < NURB; i++) left += slots[i].busy;
        if (!left) break;
        usleep(3000);
    }
    return x;
}

int us_start(int fd, int rate) {
    if (running || rate <= 0 || rate > 384000) return -1;
    fd_ = fd; rate_ = rate; stopping = failed = 0; paused = 1; acc = 0; under = 0;
    cap = rate / 3; ring = malloc((size_t)cap * FB);
    head = count = inflight = 0; played = 0; gen++;
    for (int i = 0; i < NURB; i++) {
        struct usbdevfs_urb *u = calloc(1, sizeof *u + NPKT * sizeof(struct usbdevfs_iso_packet_desc));
        u->type = USBDEVFS_URB_TYPE_ISO; u->endpoint = 0x01; u->flags = USBDEVFS_URB_ISO_ASAP;
        u->number_of_packets = NPKT; u->buffer = malloc(NPKT * MAXF * FB); u->usercontext = &slots[i];
        slots[i].urb = u; slots[i].busy = 0;
    }
    if (pthread_create(&th, NULL, loop, NULL)) return -1;
    running = 1;
    return 0;
}
void us_stop(void) {
    if (!running) return;
    stopping = 1; pthread_join(th, NULL);
    for (int i = 0; i < NURB; i++) if (!slots[i].busy) { free(slots[i].urb->buffer); free(slots[i].urb); }
    free(ring); ring = NULL; running = 0;
}
int us_write(const int32_t *src, int frames) {
    if (!running) return 0;
    pthread_mutex_lock(&mu);
    int n = cap - count < frames ? cap - count : frames;
    for (int i = 0; i < n; i++) {
        int p = (head + count + i) % cap;
        ring[2 * p] = src[2 * i]; ring[2 * p + 1] = src[2 * i + 1];
    }
    count += n;
    pthread_mutex_unlock(&mu);
    return n;
}
void us_pause(int p) { pthread_mutex_lock(&mu); paused = p; pthread_mutex_unlock(&mu); }
void us_flush(void) { pthread_mutex_lock(&mu); head = count = inflight = 0; played = 0; gen++; pthread_mutex_unlock(&mu); }
int64_t us_played(void) { pthread_mutex_lock(&mu); int64_t v = played; pthread_mutex_unlock(&mu); return v; }
int us_pending(void) { pthread_mutex_lock(&mu); int v = count + inflight; pthread_mutex_unlock(&mu); return v; }
int us_error(void) { return failed; }
int us_free(void) { pthread_mutex_lock(&mu); int v = running ? cap - count : 0; pthread_mutex_unlock(&mu); return v; }

#ifndef HOST_TEST
#define F(ret, name) JNIEXPORT ret JNICALL Java_com_myflac_player_Native_##name
F(jint, start)(JNIEnv *e, jclass c, jint fd, jint rate) { return us_start(fd, rate); }
F(void, stop)(JNIEnv *e, jclass c) { us_stop(); }
F(jint, write)(JNIEnv *e, jclass c, jintArray a, jint offset, jint frames) {
    jint *p = (*e)->GetIntArrayElements(e, a, NULL);
    int n = us_write((const int32_t *)p + 2 * offset, frames);
    (*e)->ReleaseIntArrayElements(e, a, p, JNI_ABORT);
    return n;
}
F(void, pause)(JNIEnv *e, jclass c, jboolean p) { us_pause(p); }
F(void, flush)(JNIEnv *e, jclass c) { us_flush(); }
F(jlong, played)(JNIEnv *e, jclass c) { return us_played(); }
F(jint, pending)(JNIEnv *e, jclass c) { return us_pending(); }
F(jint, error)(JNIEnv *e, jclass c) { return us_error(); }
F(jint, free)(JNIEnv *e, jclass c) { return us_free(); }
F(jint, under)(JNIEnv *e, jclass c) { return under; }
#endif
