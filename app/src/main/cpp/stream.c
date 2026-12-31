/* Isochronous PCM streamer for any USB audio class DAC: stereo, 16/24/32-bit slots, full or high speed, optional feedback endpoint */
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
#include <time.h>
#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifdef HOST_TEST
int fake_ioctl(int fd, unsigned long req, void *arg);
#define IOCTL fake_ioctl
#else
#define IOCTL ioctl
#endif

#define NURB 64
#define MAXPK 16

struct slot { struct usbdevfs_urb *urb; int real; int gen; int busy; int fb; };
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_t th;
static int running, stopping, paused, failed, fd_, rate_, gen;
static volatile int lastErr, errPk, prioNow = 99;
static volatile int under, isoerr, primed, loopDone, underEv, isoEv, underState, isoState, maxGapMs;
static volatile int64_t flushT, lastEvMs = -1, lastReap;
static int64_t nowms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000; }
static int ep_, pps_, sub_, fbep_, npkt, maxf, FB;
static int32_t *ring; static int cap, head, count, inflight;
static int64_t played;
static int64_t acc;            /* 16.16 fixed point frames carried between packets */
static int64_t nominal, fbv;   /* frames per packet, 16.16 */
static struct slot slots[NURB];
static struct slot fbslot;

static void put(uint8_t *o, int32_t v) {
    if (sub_ == 4) { o[0] = v; o[1] = v >> 8; o[2] = v >> 16; o[3] = v >> 24; }
    else if (sub_ == 3) { o[0] = v >> 8; o[1] = v >> 16; o[2] = v >> 24; }
    else { o[0] = v >> 16; o[1] = v >> 24; }
}

static int submit(struct slot *s) {
    struct usbdevfs_urb *u = s->urb;
    int frames = 0, per[MAXPK];
    for (int k = 0; k < npkt; k++) {
        acc += fbv;
        int f = (int)(acc >> 16); acc &= 0xFFFF;
        if (f > maxf) f = maxf;
        per[k] = f; frames += f;
        u->iso_frame_desc[k].length = f * FB;
        u->iso_frame_desc[k].actual_length = 0;
        u->iso_frame_desc[k].status = 0;
    }
    uint8_t *out = u->buffer;
    pthread_mutex_lock(&mu);
    int take = paused ? 0 : (count < frames ? count : frames);
    for (int i = 0; i < take; i++) {
        put(out + (size_t)i * FB, ring[2 * head]); put(out + (size_t)i * FB + sub_, ring[2 * head + 1]);
        head = (head + 1) % cap;
    }
    if (take > 0) primed = 1;
    if (!paused && primed && take < frames) {
        under++;
        if (!underState) { underEv++; lastEvMs = nowms() - flushT; }
        underState = 1;
    } else underState = 0;
    count -= take; inflight += take;
    s->real = take; s->gen = gen;
    pthread_mutex_unlock(&mu);
    memset(out + (size_t)take * FB, 0, (size_t)(frames - take) * FB);
    u->buffer_length = frames * FB;
    u->status = 0; u->actual_length = 0; u->error_count = 0;
    if (IOCTL(fd_, USBDEVFS_SUBMITURB, u) < 0) return -1;
    s->busy = 1;
    return 0;
}

static int submit_fb(void) {
    struct usbdevfs_urb *u = fbslot.urb;
    for (int k = 0; k < 8; k++) { u->iso_frame_desc[k].length = 4; u->iso_frame_desc[k].actual_length = 0; u->iso_frame_desc[k].status = 0; }
    u->buffer_length = 8 * 4; u->status = 0; u->actual_length = 0; u->error_count = 0;
    if (IOCTL(fd_, USBDEVFS_SUBMITURB, u) < 0) return -1;
    fbslot.busy = 1;
    return 0;
}

/* Feedback is only trusted inside +-0.2% of the nominal rate, so a misread value can never wreck playback. */
static void read_fb(struct usbdevfs_urb *u) {
    uint8_t *b = u->buffer;
    for (int k = 0; k < 8; k++) {
        int n = u->iso_frame_desc[k].actual_length;
        if (u->iso_frame_desc[k].status != 0 || (n != 3 && n != 4)) { b += 4; continue; }
        int64_t v = n == 4 ? ((int64_t)b[0] | b[1] << 8 | b[2] << 16 | (int64_t)b[3] << 24) : (((int64_t)b[0] | b[1] << 8 | b[2] << 16) << 2);
        if (pps_ == 1000 && n == 4) v = v; /* full speed UAC2 may also report 16.16 */
        int64_t lo = nominal - nominal / 500, hi = nominal + nominal / 500;
        if (v >= lo && v <= hi) fbv = (fbv * 15 + v) / 16;
        b += 4;
    }
}

static void *loop(void *x) {
    setpriority(PRIO_PROCESS, (id_t)syscall(SYS_gettid), -19);
    prioNow = getpriority(PRIO_PROCESS, (id_t)syscall(SYS_gettid));
    for (int i = 0; i < NURB; i++) if (submit(&slots[i]) < 0) { failed = errno ? errno : 1; break; }
    if (fbep_ && !failed) submit_fb();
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
        if (s->fb) { read_fb(r); if (submit_fb() < 0) fbep_ = 0; continue; }
        int code = r->status, bad = code != 0;
        for (int k = 0; k < r->number_of_packets; k++) if (r->iso_frame_desc[k].status != 0) { if (!code) code = r->iso_frame_desc[k].status; bad = 1; errPk++; }
        if (bad) { lastErr = code; isoerr++; if (!isoState) { isoEv++; lastEvMs = nowms() - flushT; } isoState = 1; } else isoState = 0;
        { int64_t t = nowms(); if (lastReap && t - lastReap > maxGapMs) maxGapMs = (int)(t - lastReap); lastReap = t; }
        pthread_mutex_lock(&mu);
        if (s->gen == gen) { inflight -= s->real; played += s->real; }
        pthread_mutex_unlock(&mu);
        if (submit(s) < 0) failed = errno ? errno : 1;
    }
    for (int i = 0; i < NURB; i++) if (slots[i].busy) IOCTL(fd_, USBDEVFS_DISCARDURB, slots[i].urb);
    if (fbslot.busy) IOCTL(fd_, USBDEVFS_DISCARDURB, fbslot.urb);
    for (int t = 0; t < 100; t++) {
        int left = 0;
        struct usbdevfs_urb *r = NULL;
        while (IOCTL(fd_, USBDEVFS_REAPURBNDELAY, &r) == 0) ((struct slot *)r->usercontext)->busy = 0;
        for (int i = 0; i < NURB; i++) left += slots[i].busy;
        left += fbslot.busy;
        if (!left) break;
        usleep(3000);
    }
    loopDone = 1;
    return x;
}

int us_speed(int fd) { int v = IOCTL(fd, USBDEVFS_GET_SPEED, 0); return v < 0 ? 0 : v; }

int us_start(int fd, int rate, int ep, int pps, int sub, int fbep) {
    if (running || rate <= 0 || rate > 768000 || pps <= 0 || (sub != 2 && sub != 3 && sub != 4)) return -1;
    fd_ = fd; rate_ = rate; ep_ = ep; pps_ = pps; sub_ = sub; FB = 2 * sub; fbep_ = fbep;
    npkt = pps >= 8000 ? 16 : (pps >= 1000 ? 2 : 1);
    maxf = (int)(((int64_t)rate * 1002 / 1000 + pps - 1) / pps) + 1;
    nominal = ((int64_t)rate << 16) / pps; fbv = nominal;
    stopping = failed = 0; paused = 1; acc = 0; under = 0; isoerr = 0; primed = 0; loopDone = 0; lastErr = 0; errPk = 0; underEv = isoEv = underState = isoState = maxGapMs = 0; lastEvMs = -1; lastReap = 0; flushT = nowms();
    cap = rate; ring = malloc((size_t)cap * 8);
    head = count = inflight = 0; played = 0; gen++;
    for (int i = 0; i < NURB; i++) {
        struct usbdevfs_urb *u = calloc(1, sizeof *u + MAXPK * sizeof(struct usbdevfs_iso_packet_desc));
        u->type = USBDEVFS_URB_TYPE_ISO; u->endpoint = ep; u->flags = USBDEVFS_URB_ISO_ASAP;
        u->number_of_packets = npkt; u->buffer = malloc((size_t)npkt * maxf * FB); u->usercontext = &slots[i];
        slots[i].urb = u; slots[i].busy = 0; slots[i].fb = 0;
    }
    fbslot.busy = 0; fbslot.fb = 1; fbslot.urb = NULL;
    if (fbep) {
        struct usbdevfs_urb *u = calloc(1, sizeof *u + 8 * sizeof(struct usbdevfs_iso_packet_desc));
        u->type = USBDEVFS_URB_TYPE_ISO; u->endpoint = fbep; u->flags = USBDEVFS_URB_ISO_ASAP;
        u->number_of_packets = 8; u->buffer = malloc(8 * 4); u->usercontext = &fbslot;
        fbslot.urb = u;
    }
#ifdef HOST_TEST
    if (pthread_create(&th, NULL, loop, NULL)) return -1;
#endif
    running = 1;
    return 0;
}
void us_stop(void) {
    if (!running) return;
    stopping = 1;
#ifdef HOST_TEST
    pthread_join(th, NULL);
#else
    for (int t = 0; t < 1500 && !loopDone; t++) usleep(2000);
#endif
    for (int i = 0; i < NURB; i++) if (!slots[i].busy) { free(slots[i].urb->buffer); free(slots[i].urb); }
    if (fbslot.urb && !fbslot.busy) { free(fbslot.urb->buffer); free(fbslot.urb); }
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
void us_flush(void) { pthread_mutex_lock(&mu); head = count = inflight = 0; played = 0; gen++; primed = 0; flushT = nowms(); pthread_mutex_unlock(&mu); }
int64_t us_played(void) { pthread_mutex_lock(&mu); int64_t v = played; pthread_mutex_unlock(&mu); return v; }
int us_pending(void) { pthread_mutex_lock(&mu); int v = count + inflight; pthread_mutex_unlock(&mu); return v; }
int us_error(void) { return failed; }
int us_free(void) { pthread_mutex_lock(&mu); int v = running ? cap - count : 0; pthread_mutex_unlock(&mu); return v; }

#ifndef HOST_TEST
#define F(ret, name) JNIEXPORT ret JNICALL Java_com_myflac_player_Native_##name
F(jint, start)(JNIEnv *e, jclass c, jint fd, jint rate, jint ep, jint pps, jint sub, jint fbep) { return us_start(fd, rate, ep, pps, sub, fbep); }
F(jint, speed)(JNIEnv *e, jclass c, jint fd) { return us_speed(fd); }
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
F(jint, isoErr)(JNIEnv *e, jclass c) { return isoerr; }
F(void, run)(JNIEnv *e, jclass c) { loop(NULL); }
F(jint, lastErr)(JNIEnv *e, jclass c) { return lastErr; }
F(jint, errPk)(JNIEnv *e, jclass c) { return errPk; }
F(jint, prio)(JNIEnv *e, jclass c) { return prioNow; }
F(jint, maxGap)(JNIEnv *e, jclass c) { return maxGapMs; }
F(jint, underEv)(JNIEnv *e, jclass c) { return underEv; }
F(jint, isoEv)(JNIEnv *e, jclass c) { return isoEv; }
F(jlong, lastEv)(JNIEnv *e, jclass c) { return (jlong)lastEvMs; }
#endif
