/* Streaming WSOLA time-stretch (tempo change, pitch kept). Stereo int32 in, stereo int32 out. */
#ifndef HOST_TEST
#include <jni.h>
#endif
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

static int rate, N, Hs, D, ds;
static double speed = 1.0, nextA;
static float *inL, *inR, *mono; static long inBase; static int inLen, inCap;
static float *win, *accL, *accR;
static long prevS; static int havePrev;
static int32_t *oq; static int oqCap, oqHead, oqLen;

static void grow(int need) {
    if (need <= inCap) return;
    int c = inCap ? inCap : 1 << 16;
    while (c < need) c *= 2;
    inL = realloc(inL, c * sizeof(float)); inR = realloc(inR, c * sizeof(float)); mono = realloc(mono, c * sizeof(float));
    inCap = c;
}

void st_clear(void) {
    inBase = 0; inLen = 0; nextA = 0; havePrev = 0; prevS = 0; oqHead = oqLen = 0;
    if (accL) { memset(accL, 0, N * sizeof(float)); memset(accR, 0, N * sizeof(float)); }
}

void st_start(int r) {
    rate = r; N = (int)(r * 0.040) & ~1; Hs = N / 2; D = (int)(r * 0.008); ds = r / 11025; if (ds < 1) ds = 1;
    free(win); free(accL); free(accR);
    win = malloc(N * sizeof(float)); accL = calloc(N, sizeof(float)); accR = calloc(N, sizeof(float));
    for (int i = 0; i < N; i++) win[i] = 0.5f - 0.5f * cosf(2.0f * (float)M_PI * i / N);
    st_clear();
}

void st_speed(double s) { speed = s < 0.25 ? 0.25 : (s > 4.0 ? 4.0 : s); }

static void oq_add(float l, float r) {
    if (oqLen == 0) oqHead = 0;
    if (oqHead + oqLen + 2 > oqCap) {
        if (oqHead) { memmove(oq, oq + oqHead, oqLen * sizeof(int32_t)); oqHead = 0; }
        if (oqLen + 2 > oqCap) { oqCap = oqCap ? oqCap * 2 : 1 << 16; oq = realloc(oq, oqCap * sizeof(int32_t)); }
    }
    double a = l * 2147483648.0, b = r * 2147483648.0;
    a = a > 2147483647.0 ? 2147483647.0 : (a < -2147483648.0 ? -2147483648.0 : a);
    b = b > 2147483647.0 ? 2147483647.0 : (b < -2147483648.0 ? -2147483648.0 : b);
    oq[oqHead + oqLen] = (int32_t)lrint(a); oq[oqHead + oqLen + 1] = (int32_t)lrint(b);
    oqLen += 2;
}

static void process(void) {
    for (;;) {
        long A = (long)floor(nextA + 0.5);
        long end = inBase + inLen;
        long need = A + D + N;
        if (havePrev && prevS + Hs + N > need) need = prevS + Hs + N;
        if (need > end) return;
        long S;
        if (!havePrev) S = A < inBase ? inBase : A;
        else {
            long lo = A - D, hi = A + D;
            if (lo < inBase) lo = inBase;
            if (hi + N > end) hi = end - N;
            const float *c = mono + (prevS + Hs - inBase);
            int cnt = N / ds;
            double best = -1e30; long bp = lo < hi ? lo : hi;
            for (int pass = 0; pass < 2; pass++) {
                long from = lo, to = hi, step = ds;
                if (pass) { from = bp - ds; to = bp + ds; step = 1; if (from < lo) from = lo; if (to > hi) to = hi; best = -1e30; }
                for (long p = from; p <= to; p += step) {
                    const float *x = mono + (p - inBase);
                    double cr = 0, en = 1e-9;
                    for (int j = 0; j < cnt; j++) { float xv = x[j * ds]; cr += c[j * ds] * xv; en += xv * xv; }
                    double sc = cr / sqrt(en);
                    if (sc > best) { best = sc; bp = p; }
                }
            }
            S = bp;
        }
        const float *xl = inL + (S - inBase), *xr = inR + (S - inBase);
        for (int i = 0; i < N; i++) {
            float w = (!havePrev && i < Hs) ? 1.0f : win[i];
            accL[i] += w * xl[i]; accR[i] += w * xr[i];
        }
        for (int i = 0; i < Hs; i++) oq_add(accL[i], accR[i]);
        memmove(accL, accL + Hs, Hs * sizeof(float)); memmove(accR, accR + Hs, Hs * sizeof(float));
        memset(accL + Hs, 0, Hs * sizeof(float)); memset(accR + Hs, 0, Hs * sizeof(float));
        havePrev = 1; prevS = S; nextA += Hs * speed;
        long keep = (long)floor(nextA + 0.5) - D; if (prevS + Hs < keep) keep = prevS + Hs;
        if (keep > inBase) {
            long drop = keep - inBase; if (drop > inLen) drop = inLen;
            memmove(inL, inL + drop, (inLen - drop) * sizeof(float)); memmove(inR, inR + drop, (inLen - drop) * sizeof(float)); memmove(mono, mono + drop, (inLen - drop) * sizeof(float));
            inLen -= (int)drop; inBase += drop;
        }
    }
}

void st_push(const int32_t *src, int frames) {
    grow(inLen + frames);
    for (int i = 0; i < frames; i++) {
        float l = src[2 * i] / 2147483648.0f, r = src[2 * i + 1] / 2147483648.0f;
        inL[inLen + i] = l; inR[inLen + i] = r; mono[inLen + i] = 0.5f * (l + r);
    }
    inLen += frames;
    process();
}
void st_flush(void) {
    int pad = N + D + Hs + 16;
    grow(inLen + pad);
    memset(inL + inLen, 0, pad * sizeof(float)); memset(inR + inLen, 0, pad * sizeof(float)); memset(mono + inLen, 0, pad * sizeof(float));
    inLen += pad;
    process();
}
int st_avail(void) { return oqLen / 2; }
int st_pull(int32_t *dst, int max) {
    int n = oqLen / 2; if (n > max) n = max;
    memcpy(dst, oq + oqHead, (size_t)n * 2 * sizeof(int32_t));
    oqHead += 2 * n; oqLen -= 2 * n;
    return n;
}

#ifndef HOST_TEST
#define F(ret, name) JNIEXPORT ret JNICALL Java_com_myflac_player_Native_##name
F(void, stretchStart)(JNIEnv *e, jclass c, jint r) { st_start(r); }
F(void, stretchSpeed)(JNIEnv *e, jclass c, jdouble s) { st_speed(s); }
F(void, stretchClear)(JNIEnv *e, jclass c) { st_clear(); }
F(void, stretchFlush)(JNIEnv *e, jclass c) { st_flush(); }
F(void, stretchPush)(JNIEnv *e, jclass c, jintArray a, jint frames) {
    jint *p = (*e)->GetIntArrayElements(e, a, NULL);
    st_push((const int32_t *)p, frames);
    (*e)->ReleaseIntArrayElements(e, a, p, JNI_ABORT);
}
F(jint, stretchAvail)(JNIEnv *e, jclass c) { return st_avail(); }
F(jint, stretchPull)(JNIEnv *e, jclass c, jintArray a, jint max) {
    jint *p = (*e)->GetIntArrayElements(e, a, NULL);
    int n = st_pull((int32_t *)p, max);
    (*e)->ReleaseIntArrayElements(e, a, p, 0);
    return n;
}
#endif
