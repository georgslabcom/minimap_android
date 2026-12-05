/*
 * JNI glue between Kotlin (minimap.android.Native) and the app core. Every function is
 * called on the app's driver thread (Driver.kt), never on two threads at once.
 *
 * A frame is recorded, not drawn: the driver's line callback appends to a list of points
 * that is cut into runs of one style (class, pass, width), so that Kotlin draws each run with
 * one Canvas.drawLines call. Labels go into a list of (x, y, angle, class) plus their UTF-8
 * bytes. Strings cross the boundary as UTF-8 bytes: JNI's own string functions use
 * "modified UTF-8", which differs for characters outside the BMP.
 *
 * What can fail here is checked: a JNI call that returns nothing (no memory) ends the
 * function at once, with Java's exception still pending for the caller, and no JNI call
 * follows a pending exception. Array regions are copied with the JNI functions that check
 * the bounds themselves.
 *
 * This file is also built for the PC and run there with the app's Kotlin classes
 * (tests/host/CMakeLists.txt, app/src/test/java/minimap/android/NativeTest.kt).
 */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "app_core.h"

/* ---------------------------------------------------------------- constants in Kotlin
 * Native.kt has copies of these values of the driver and the app core (Kotlin cannot read a
 * C header). A value that changes here stops the build at its line: change the copy in
 * Native.kt and the number here together. */
#define KOTLIN_HAS(name, c_value, kotlin_value) typedef char kotlin_##name[(c_value) == (kotlin_value) ? 1 : -1]
KOTLIN_HAS(OK, MM_OK, 0);
KOTLIN_HAS(E_NOFIX, APP_E_NOFIX, -101);
KOTLIN_HAS(CLASS_COUNT, MM_CLASS_COUNT, 15);
KOTLIN_HAS(ROUTE_CLASS, MM_ROUTE_CLASS, 15);
KOTLIN_HAS(PLACE_CLASS, MM_PLACE_CLASS, 16);
KOTLIN_HAS(NUMBER_CLASS, MM_NUMBER_CLASS, 19);
KOTLIN_HAS(CLASS_CLOSED, APP_CLASS_CLOSED, 24);
KOTLIN_HAS(CLASS_JAM, APP_CLASS_JAM, 25);
KOTLIN_HAS(PASS_CASING, MM_PASS_CASING, 0);
KOTLIN_HAS(PASS_FILL, MM_PASS_FILL, 1);
KOTLIN_HAS(NAV_ON_ROUTE, MM_NAV_ON_ROUTE, 0x10);
KOTLIN_HAS(NAV_OFF_ROUTE, MM_NAV_OFF_ROUTE, 0x20);
KOTLIN_HAS(NAV_ARRIVED, MM_NAV_ARRIVED, 0x40);
KOTLIN_HAS(SAY_NAME, APP_SAY_NAME, 2);
KOTLIN_HAS(SAY_NAME_END, APP_SAY_NAME_END, 3);
KOTLIN_HAS(FIX_REROUTED, APP_FIX_REROUTED, 1);
KOTLIN_HAS(FIX_ROUTED, APP_FIX_ROUTED, 2);
KOTLIN_HAS(FIX_ARRIVED, APP_FIX_ARRIVED, 8);
KOTLIN_HAS(MAN_NONE, MM_NAV_NONE, 0);
KOTLIN_HAS(MAN_ARRIVE, MM_NAV_ARRIVE, 1);
KOTLIN_HAS(MAN_TURN_SLIGHT, MM_NAV_TURN_SLIGHT, 2);
KOTLIN_HAS(MAN_TURN, MM_NAV_TURN, 3);
KOTLIN_HAS(MAN_TURN_SHARP, MM_NAV_TURN_SHARP, 4);
KOTLIN_HAS(MAN_KEEP, MM_NAV_KEEP, 5);
KOTLIN_HAS(MAN_EXIT, MM_NAV_EXIT, 6);
KOTLIN_HAS(MAN_JOIN, MM_NAV_JOIN, 7);
KOTLIN_HAS(MAN_ROUNDABOUT, MM_NAV_ROUNDABOUT, 8);
KOTLIN_HAS(MAN_ROUNDABOUT_EXIT, MM_NAV_ROUNDABOUT_EXIT, 9);
KOTLIN_HAS(MAN_NAME, MM_NAV_NAME, 10);
KOTLIN_HAS(ROUTE_THROUGH, MM_ROUTE_THROUGH, 0x10);
KOTLIN_HAS(PART_SEP, APP_PART_SEP, 0x1f);
/* the layout of a recorded frame: Kotlin unpacks the key of a run as class * 4 + pass */
KOTLIN_HAS(PASSES, MM_PASS_THIN < 4, 1);

/* ---------------------------------------------------------------- frame recording */
typedef struct {
    float *v;
    size_t n, cap;
} fbuf;

static fbuf g_pts;          /* x0 y0 x1 y1 per line */
static fbuf g_runs;         /* key width start count per run (start, count: floats in g_pts) */
static fbuf g_tmeta;        /* x y angle cls start len per label (start, len: bytes in g_tb) */
static char *g_tb;
static size_t g_ntb, g_ctb;
static int g_overflow;

#define MAX_FLOATS (8u << 20)          /* 32 MB of points: far more than a frame has */
#define MAX_TEXT (1u << 20)            /* bytes of labels in a frame, likewise */
/* a run's start and a label's place in its list are handed over as floats: exact up to 2^24 */
typedef char starts_exact[MAX_FLOATS <= (1u << 24) && MAX_TEXT <= (1u << 24) ? 1 : -1];

static int fb_reserve(fbuf *b, size_t more)
{
    if (b->n + more <= b->cap) return 1;
    size_t cap = b->cap ? b->cap * 2 : 4096;
    while (cap < b->n + more) cap *= 2;
    if (cap > MAX_FLOATS) { g_overflow = 1; return 0; }
    float *v = realloc(b->v, cap * sizeof(float));
    if (!v) { g_overflow = 1; return 0; }
    b->v = v;
    b->cap = cap;
    return 1;
}

static void rec_line(void *u, int16_t x0, int16_t y0, int16_t x1, int16_t y1, const mm_style *st)
{
    (void)u;
    float key = (float)(st->cls * 4 + st->pass);
    if (!fb_reserve(&g_pts, 4)) return;
    float *r = g_runs.n ? &g_runs.v[g_runs.n - 4] : NULL;
    if (!r || r[0] != key || r[1] != st->width) {
        if (!fb_reserve(&g_runs, 4)) return;
        r = &g_runs.v[g_runs.n];
        r[0] = key;
        r[1] = st->width;
        r[2] = (float)g_pts.n;
        r[3] = 0;
        g_runs.n += 4;
    }
    float *p = &g_pts.v[g_pts.n];
    p[0] = x0; p[1] = y0; p[2] = x1; p[3] = y1;
    g_pts.n += 4;
    r[3] += 4;
}

static void rec_text(void *u, const char *utf8, int16_t x, int16_t y, float angle, const mm_style *st)
{
    (void)u;
    size_t len = strlen(utf8);
    if (g_ntb + len > MAX_TEXT) { g_overflow = 1; return; }
    if (!fb_reserve(&g_tmeta, 6)) return;
    if (g_ntb + len > g_ctb) {
        size_t cap = g_ctb ? g_ctb * 2 : 4096;
        while (cap < g_ntb + len) cap *= 2;
        char *b = realloc(g_tb, cap);
        if (!b) { g_overflow = 1; return; }
        g_tb = b;
        g_ctb = cap;
    }
    memcpy(g_tb + g_ntb, utf8, len);
    for (size_t i = 0; i < len; i++)
        if (g_tb[g_ntb + i] == 0x1f) g_tb[g_ntb + i] = ' ';     /* name and reference number */
    float *m = &g_tmeta.v[g_tmeta.n];
    m[0] = x; m[1] = y; m[2] = angle; m[3] = st->cls; m[4] = (float)g_ntb; m[5] = (float)len;
    g_tmeta.n += 6;
    g_ntb += len;
}

/* text width from Kotlin's Paint, during the render call */
static JNIEnv *g_env;
static jobject g_measurer;
static jmethodID g_mid_width;

static int rec_width(void *u, const char *utf8, const mm_style *st)
{
    (void)u;
    size_t len = strlen(utf8);
    if (!g_env || !g_measurer || !g_mid_width) return (int)len * 7;
    jbyteArray a = (*g_env)->NewByteArray(g_env, (jsize)len);
    if (!a) {                                  /* no memory: an estimate, and the frame goes on */
        (*g_env)->ExceptionClear(g_env);
        return (int)len * 7;
    }
    (*g_env)->SetByteArrayRegion(g_env, a, 0, (jsize)len, (const jbyte *)utf8);
    jint w = (*g_env)->CallIntMethod(g_env, g_measurer, g_mid_width, a, (jint)st->cls);
    (*g_env)->DeleteLocalRef(g_env, a);
    if ((*g_env)->ExceptionCheck(g_env)) {
        (*g_env)->ExceptionClear(g_env);
        return (int)len * 7;
    }
    return w;
}

/* ---------------------------------------------------------------- Kotlin's classes
 * Two classes of Kotlin are used here by the names of their fields: nState fills an AppState
 * (Native.kt), nTrafficSet reads TrafficEvents (traffic/Traffic.kt). The fields are looked up
 * once, when the library is loaded: one that Kotlin does not have, or has with another type,
 * ends the load there with Java's NoSuchFieldError, instead of a wrong value on the screen.
 *
 * STATE_FIELDS has one line per field of AppState: its name, its type (Z boolean, I int,
 * J long, D double, S String) and its value, where s is the core's state and t the texts of
 * nState. To show one more value: a line here and a field of that name in AppState. A field
 * of AppState without a line here is found by the test on the PC. */
#define STATE_FIELDS(F) \
    F(haveStart, Z, s->have_start) \
    F(lon0, D, s->rs[0]) \
    F(lat0, D, s->rs[1]) \
    F(haveGoal, Z, s->have_goal) \
    F(lon1, D, s->rs[2]) \
    F(lat1, D, s->rs[3]) \
    F(fromFix, Z, s->from_fix) \
    F(haveRoute, Z, s->route.n > 0 && s->route_err == MM_OK) \
    F(routeErr, I, s->route_err) \
    F(routeTried, Z, s->route_tried) \
    F(lengthM, D, s->route.length_m) \
    F(timeS, D, s->route.time_s) \
    F(uturn, Z, s->route.uturn) \
    F(routeMs, D, s->route_ms) \
    F(restricted, I, s->route.restricted) \
    F(routeGen, J, s->route_gen) \
    F(reroutes, I, s->reroutes) \
    F(nMaps, I, s->n_maps) \
    F(haveFix, Z, s->have_fix) \
    F(fixLon, D, s->fix.lon) \
    F(fixLat, D, s->fix.lat) \
    F(fixSpeed, D, s->fix.speed) \
    F(posOk, Z, s->have_fix && s->pos_err == MM_OK) \
    F(hereLon, D, t.here_lon) \
    F(hereLat, D, t.here_lat) \
    F(posName, S, t.pos_name) \
    F(heading, D, app_heading()) \
    F(haveProg, Z, s->have_prog) \
    F(progFlags, I, s->prog.flags) \
    F(doneM, D, s->prog.done_m) \
    F(leftM, D, s->prog.left_m) \
    F(leftS, D, s->prog.left_s) \
    F(distM, D, s->prog.dist_m) \
    F(nextType, I, s->prog.next.type) \
    F(nextSide, I, s->prog.next.side) \
    F(nextExit, I, s->prog.next.exit) \
    F(nextDist, D, s->prog.next.dist_m) \
    F(nextAngle, I, s->prog.next.angle) \
    F(instr, S, t.instr) \
    F(dist, S, t.dist) \
    F(road, S, t.road) \
    F(say, S, s->say) \
    F(sayCountry, S, s->say_country) \
    F(saySeq, J, s->say_seq) \
    F(offer, Z, s->offer) \
    F(offerSecs, D, s->offer && s->offer_until_ms > s->fix.time_ms \
                        ? (double)(s->offer_until_ms - s->fix.time_ms) / 1000.0 : 0.0) \
    F(leftSTraffic, D, app_left_s()) \
    F(closedAheadM, D, s->have_ahead ? s->ahead.closed_m : -1.0) \
    F(delayAheadS, D, s->have_ahead ? s->ahead.delay_s : 0.0)

typedef struct { const char *name, *sig; } field_name;

#define SIG_Z "Z"
#define SIG_I "I"
#define SIG_J "J"
#define SIG_D "D"
#define SIG_S "Ljava/lang/String;"
enum {
#define F(name, type, value) SF_##name,
    STATE_FIELDS(F)
#undef F
    SF_COUNT
};
static const field_name state_field[SF_COUNT] = {
#define F(name, type, value) {#name, SIG_##type},
    STATE_FIELDS(F)
#undef F
};
static jfieldID g_sf[SF_COUNT];

/* what the core takes of a TrafficEvent (app_event) */
enum { EF_CLOSED, EF_DELAY, EF_LENGTH, EF_LINE, EF_COUNT };
static const field_name event_field[EF_COUNT] = {{"closed", "Z"}, {"delayS", "I"}, {"lengthM", "F"}, {"line", "[D"}};
static jfieldID g_ef[EF_COUNT];

/* the fields of a class by their names; 0 = one is not there (Java's exception names it) */
static int find_fields(JNIEnv *env, const char *class_name, const field_name *f, jfieldID *id, int n)
{
    jclass c = (*env)->FindClass(env, class_name);
    if (!c) return 0;
    for (int i = 0; i < n; i++) {
        id[i] = (*env)->GetFieldID(env, c, f[i].name, f[i].sig);
        if (!id[i]) return 0;
    }
    /* the class is kept, and with it its fields' ids, for as long as the library is loaded */
    return (*env)->NewGlobalRef(env, c) != NULL;
}

/* ---------------------------------------------------------------- strings */
static jclass g_string;
static jmethodID g_string_ctor;
static jstring g_utf8;

/* set up once when the library is loaded, so that jstr() works on any thread, and Kotlin's
 * fields are known to be there */
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)reserved;
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass c = (*env)->FindClass(env, "java/lang/String");
    if (!c) return JNI_ERR;
    g_string = (jclass)(*env)->NewGlobalRef(env, c);
    if (!g_string) return JNI_ERR;
    g_string_ctor = (*env)->GetMethodID(env, g_string, "<init>", "([BLjava/lang/String;)V");
    jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (!g_string_ctor || !utf8) return JNI_ERR;
    g_utf8 = (jstring)(*env)->NewGlobalRef(env, utf8);
    if (!g_utf8) return JNI_ERR;
    if (!find_fields(env, "minimap/android/AppState", state_field, g_sf, SF_COUNT) ||
        !find_fields(env, "minimap/android/traffic/TrafficEvent", event_field, g_ef, EF_COUNT))
        return JNI_ERR;
    return JNI_VERSION_1_6;
}

static jstring jstr(JNIEnv *env, const char *s)
{
    jsize n = (jsize)strlen(s);
    jbyteArray a = (*env)->NewByteArray(env, n);
    if (!a) return NULL;                       /* no memory: Java's exception is pending */
    (*env)->SetByteArrayRegion(env, a, 0, n, (const jbyte *)s);
    jstring r = (jstring)(*env)->NewObject(env, g_string, g_string_ctor, a, g_utf8);
    (*env)->DeleteLocalRef(env, a);
    return r;
}

/* A file's path as UTF-8 bytes, like every text (GetStringUTFChars would give modified
 * UTF-8: another file name for a character outside the Basic Multilingual Plane). 0 = none,
 * or longer than a path can be: it is not cut, which would name another file. */
static int path_to_c(JNIEnv *env, jbyteArray a, char *out, size_t cap)
{
    jsize n = a ? (*env)->GetArrayLength(env, a) : 0;
    if (n <= 0 || (size_t)n >= cap) return 0;
    (*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)out);
    out[n] = 0;
    return strlen(out) == (size_t)n;   /* no 0 inside */
}

/* "ok" or "error", APP_PART_SEP, the core's answer */
static jstring map_answer(JNIEnv *env, int e, const char *msg)
{
    char out[220];
    snprintf(out, sizeof out, "%s%c%s", e == MM_OK ? "ok" : "error", APP_PART_SEP, msg);
    return jstr(env, out);
}

/* a 0-terminated copy of a Java byte array (UTF-8) */
static void bytes_to_c(JNIEnv *env, jbyteArray a, char *out, size_t cap)
{
    jsize n = a ? (*env)->GetArrayLength(env, a) : 0;
    if ((size_t)n >= cap) n = (jsize)(cap - 1);
    if (n > 0) (*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)out);
    out[n] = 0;
}

/* a String[] of n C strings */
static jobjectArray jstrs(JNIEnv *env, int n, const char *(*get)(int i, void *u), void *u)
{
    jobjectArray a = (*env)->NewObjectArray(env, n, g_string, NULL);
    if (!a) return NULL;
    for (int i = 0; i < n; i++) {
        jstring s = jstr(env, get(i, u));
        if (!s) return NULL;
        (*env)->SetObjectArrayElement(env, a, i, s);
        (*env)->DeleteLocalRef(env, s);
    }
    return a;
}

/* for jstrs: the strings of rows of 'len' bytes each */
typedef struct { const char *row; size_t len; } rows;
static const char *row_at(int i, void *u) { return ((const rows *)u)->row + (size_t)i * ((const rows *)u)->len; }

#define FN(name) Java_minimap_android_Native_##name

/* ---------------------------------------------------------------- maps and cache */
JNIEXPORT jint JNICALL FN(nInit)(JNIEnv *env, jclass cls, jint cache_kb)
{
    (void)env; (void)cls;
    return app_init((uint32_t)cache_kb);
}

JNIEXPORT void JNICALL FN(nCloseMaps)(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    app_close_maps();
}

JNIEXPORT jstring JNICALL FN(nOpenMap)(JNIEnv *env, jclass cls, jbyteArray path)
{
    (void)cls;
    char p[4096], msg[200];
    /* (a path that is none: the core's answer for a file it cannot read) */
    int e = app_open_map(path_to_c(env, path, p, sizeof p) ? p : "", msg, sizeof msg);
    return map_answer(env, e, msg);
}

JNIEXPORT jstring JNICALL FN(nCheckFile)(JNIEnv *env, jclass cls, jbyteArray path)
{
    (void)cls;
    char p[4096], msg[200];
    int e = app_check_file(path_to_c(env, path, p, sizeof p) ? p : "", msg, sizeof msg);
    return map_answer(env, e, msg);
}

JNIEXPORT jboolean JNICALL FN(nDataCentre)(JNIEnv *env, jclass cls, jdoubleArray out)
{
    (void)cls;
    double v[2];
    if (app_data_centre(&v[0], &v[1]) != MM_OK) return JNI_FALSE;
    (*env)->SetDoubleArrayRegion(env, out, 0, 2, v);
    return JNI_TRUE;
}

/* ---------------------------------------------------------------- rendering */
/* counts: [0] point floats, [1] run floats, [2] label floats, [3] label bytes, [4] overflow */
JNIEXPORT jint JNICALL FN(nRender)(JNIEnv *env, jclass cls, jdouble lon, jdouble lat, jfloat zoom, jint w, jint h,
                                   jobject measurer, jintArray counts)
{
    (void)cls;
    g_pts.n = g_runs.n = g_tmeta.n = 0;
    g_ntb = 0;
    g_overflow = 0;
    g_env = env;
    g_measurer = measurer;
    g_mid_width = NULL;
    if (measurer) {
        jclass mc = (*env)->GetObjectClass(env, measurer);
        g_mid_width = (*env)->GetMethodID(env, mc, "textWidth", "([BI)I");
        (*env)->DeleteLocalRef(env, mc);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); g_mid_width = NULL; }
    }
    if (w > 4000) w = 4000;                    /* the view's sizes are 16 bits; none below 1 */
    if (h > 4000) h = 4000;
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    mm_view v = {lon, lat, zoom, (int16_t)w, (int16_t)h, -1};
    app_sink sink = {rec_line, rec_text, rec_width, NULL};
    int e = app_render(&v, 1, 0, &sink);           /* road outlines and all labels */
    g_env = NULL;
    g_measurer = NULL;
    jint c[5] = {(jint)g_pts.n, (jint)g_runs.n, (jint)g_tmeta.n, (jint)g_ntb, g_overflow};
    (*env)->SetIntArrayRegion(env, counts, 0, 5, c);
    return e;
}

/* copy the recorded frame into Kotlin's arrays (sized from the counts of nRender) */
JNIEXPORT void JNICALL FN(nCopyFrame)(JNIEnv *env, jclass cls, jfloatArray pts, jfloatArray runs, jfloatArray tmeta,
                                      jbyteArray tbytes)
{
    (void)cls;
    /* an array that is too short: Java's exception, and nothing more is copied */
    if (g_pts.n) (*env)->SetFloatArrayRegion(env, pts, 0, (jsize)g_pts.n, g_pts.v);
    if ((*env)->ExceptionCheck(env)) return;
    if (g_runs.n) (*env)->SetFloatArrayRegion(env, runs, 0, (jsize)g_runs.n, g_runs.v);
    if ((*env)->ExceptionCheck(env)) return;
    if (g_tmeta.n) (*env)->SetFloatArrayRegion(env, tmeta, 0, (jsize)g_tmeta.n, g_tmeta.v);
    if ((*env)->ExceptionCheck(env)) return;
    if (g_ntb) (*env)->SetByteArrayRegion(env, tbytes, 0, (jsize)g_ntb, (const jbyte *)g_tb);
}

/* ---------------------------------------------------------------- route */
JNIEXPORT void JNICALL FN(nSetEnds)(JNIEnv *env, jclass cls, jboolean have_start, jdouble lon0, jdouble lat0,
                                    jboolean from_fix, jboolean have_goal, jdouble lon1, jdouble lat1)
{
    (void)env; (void)cls;
    app_set_ends(have_start, lon0, lat0, from_fix, have_goal, lon1, lat1);
}

JNIEXPORT jint JNICALL FN(nRoute)(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    return app_route();
}

JNIEXPORT void JNICALL FN(nRouteClear)(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    app_route_clear();
}

/* ---------------------------------------------------------------- GPS */
JNIEXPORT jint JNICALL FN(nFix)(JNIEnv *env, jclass cls, jdouble lon, jdouble lat, jfloat speed, jfloat course,
                                jlong time_ms)
{
    (void)env; (void)cls;
    mm_nav_fix f = {lon, lat, speed, course, (uint64_t)time_ms};
    return app_fix(&f);
}

JNIEXPORT void JNICALL FN(nFixClear)(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    app_fix_clear();
}

/* The state the UI shows, into an AppState: every field of STATE_FIELDS, by its name. Among
 * them the texts: the road of the last fix, the next manoeuvre for the screen (instruction,
 * distance, the road the vehicle is on) and the last announcement. */
static int set_str(JNIEnv *env, jobject o, jfieldID f, const char *text)
{
    jstring js = jstr(env, text);
    if (!js) return 0;                         /* no memory: Java's exception is pending */
    (*env)->SetObjectField(env, o, f, js);
    (*env)->DeleteLocalRef(env, js);
    return 1;
}

#define SET_Z(o, f, v) ((*env)->SetBooleanField(env, o, f, (v) ? JNI_TRUE : JNI_FALSE), 1)
#define SET_I(o, f, v) ((*env)->SetIntField(env, o, f, (jint)(v)), 1)
#define SET_J(o, f, v) ((*env)->SetLongField(env, o, f, (jlong)(v)), 1)
#define SET_D(o, f, v) ((*env)->SetDoubleField(env, o, f, (jdouble)(v)), 1)
#define SET_S(o, f, v) set_str(env, o, f, v)

JNIEXPORT void JNICALL FN(nState)(JNIEnv *env, jclass cls, jobject out)
{
    (void)cls;
    if (!out) return;
    const app_state *s = app_get();
    struct { char pos_name[MM_NAME_MAX], instr[200], dist[32], road[MM_NAME_MAX + 16]; double here_lon, here_lat; } t;
    app_pos_name(t.pos_name, sizeof t.pos_name);
    app_here(&t.here_lon, &t.here_lat);
    app_nav_text(t.instr, sizeof t.instr, t.dist, sizeof t.dist, t.road, sizeof t.road);
    int ok = 1;                                /* 0: a text was not set, and nothing after it is */
#define F(name, type, value) if (ok) ok = SET_##type(out, g_sf[SF_##name], value);
    STATE_FIELDS(F)
#undef F
}

/* the road nearest to a point picked on the map, "" = none */
JNIEXPORT jstring JNICALL FN(nDescribe)(JNIEnv *env, jclass cls, jdouble lon, jdouble lat)
{
    (void)cls;
    char road[MM_NAME_MAX + 16];
    app_describe(lon, lat, road, sizeof road);
    return jstr(env, road);
}

/* names on the maps that begin with the typed text, exactly as typed */
static char g_sug[16][APP_SUGGEST_LEN];

JNIEXPORT jobjectArray JNICALL FN(nSuggest)(JNIEnv *env, jclass cls, jbyteArray prefix)
{
    (void)cls;
    char p[256];
    bytes_to_c(env, prefix, p, sizeof p);
    rows r = {g_sug[0], APP_SUGGEST_LEN};
    return jstrs(env, app_suggest(p, g_sug, 16), row_at, &r);
}

/* every place and street occurrence of the query (or the position typed), nearest first:
 * what, APP_PART_SEP, area each, and lon, lat, distance in out (3 per match, out.length / 3
 * at most) */
static app_match g_match[64];
static char g_mtext[300];
static const char *match_at(int i, void *u)
{
    (void)u;
    snprintf(g_mtext, sizeof g_mtext, "%s%c%s", g_match[i].what, APP_PART_SEP, g_match[i].area);
    return g_mtext;
}

JNIEXPORT jobjectArray JNICALL FN(nMatches)(JNIEnv *env, jclass cls, jbyteArray query, jdouble ref_lon,
                                            jdouble ref_lat, jdoubleArray out)
{
    (void)cls;
    char q[256];
    bytes_to_c(env, query, q, sizeof q);
    int max = (*env)->GetArrayLength(env, out) / 3;
    if (max > 64) max = 64;
    int n = app_matches(q, ref_lon, ref_lat, g_match, max);
    if (n > max) n = max;
    for (int i = 0; i < n; i++) {
        double v[3] = {g_match[i].lon, g_match[i].lat, g_match[i].dist_m};
        (*env)->SetDoubleArrayRegion(env, out, i * 3, 3, v);
    }
    if ((*env)->ExceptionCheck(env)) return NULL;
    return jstrs(env, n, match_at, NULL);
}

JNIEXPORT void JNICALL FN(nSetUseRestricted)(JNIEnv *env, jclass cls, jboolean on)
{
    (void)env; (void)cls;
    app_set_use_restricted(on);
}

/* ---------------------------------------------------------------- traffic */
/* All events at once, as TrafficEvents: of each its closed, delayS, lengthM and line (lon,
 * lat per point). Returns 1 if the route, not driven yet, was searched again because of them
 * (app_traffic_check_route). More than MAX_EVENTS, and the events from the one on that would
 * make more than MAX_EVENT_POINTS, are left out: far more than the core takes. Without the
 * memory to hand them over, the events stay as they were. */
#define MAX_EVENTS 16384
#define MAX_EVENT_POINTS (1 << 20)     /* 16 MB of positions */

JNIEXPORT jint JNICALL FN(nTrafficSet)(JNIEnv *env, jclass cls, jobjectArray events)
{
    (void)cls;
    jsize n = events ? (*env)->GetArrayLength(env, events) : 0;
    if (n > MAX_EVENTS) n = MAX_EVENTS;
    app_event *ev = malloc((size_t)(n > 0 ? n : 1) * sizeof *ev);
    if (!ev) return 0;
    /* first what each event says and how long its line is, then one block for all points */
    jsize total = 0;
    for (jsize i = 0; i < n; i++) {
        jobject o = (*env)->GetObjectArrayElement(env, events, i);
        jdoubleArray line = o ? (jdoubleArray)(*env)->GetObjectField(env, o, g_ef[EF_LINE]) : NULL;
        jsize np = line ? (*env)->GetArrayLength(env, line) / 2 : 0;
        if (np > MAX_EVENT_POINTS - total) {
            n = i;
        } else {
            ev[i].line = NULL;
            ev[i].n_pts = np;
            ev[i].delay_s = o ? (*env)->GetIntField(env, o, g_ef[EF_DELAY]) : 0;
            ev[i].length_m = o ? (*env)->GetFloatField(env, o, g_ef[EF_LENGTH]) : 0.0f;
            ev[i].closed = o && (*env)->GetBooleanField(env, o, g_ef[EF_CLOSED]) ? 1 : 0;
            total += np;
        }
        if (line) (*env)->DeleteLocalRef(env, line);
        if (o) (*env)->DeleteLocalRef(env, o);
    }
    double *pts = malloc((size_t)(total > 0 ? total : 1) * 2 * sizeof *pts);
    int ok = pts != NULL;
    jsize at = 0;
    for (jsize i = 0; ok && i < n; at += ev[i].n_pts, i++) {
        if (ev[i].n_pts < 1) continue;
        jobject o = (*env)->GetObjectArrayElement(env, events, i);
        jdoubleArray line = o ? (jdoubleArray)(*env)->GetObjectField(env, o, g_ef[EF_LINE]) : NULL;
        /* a line that is shorter now than it was above: Java's exception, and no events are set */
        if (line) (*env)->GetDoubleArrayRegion(env, line, 0, 2 * ev[i].n_pts, pts + 2 * (size_t)at);
        ok = line && !(*env)->ExceptionCheck(env);
        ev[i].line = pts + 2 * (size_t)at;
        if (line) (*env)->DeleteLocalRef(env, line);
        if (o) (*env)->DeleteLocalRef(env, o);
    }
    int again = 0;
    if (ok) {
        app_traffic_set(ev, (int)n);
        again = app_traffic_check_route();
    }
    free(pts);
    free(ev);
    return again;
}

/* the new route that is offered for traffic ahead is not searched */
JNIEXPORT void JNICALL FN(nTrafficCancel)(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    app_traffic_cancel();
}

JNIEXPORT void JNICALL FN(nSetJamAreas)(JNIEnv *env, jclass cls, jboolean on)
{
    (void)env; (void)cls;
    app_set_jam_areas(on);
}

/* the cells along the route ahead: x, y pairs into out; returns how many */
JNIEXPORT jint JNICALL FN(nTrafficCells)(JNIEnv *env, jclass cls, jdouble cell_lon, jdouble cell_lat,
                                         jfloat ahead_m, jfloat margin_m, jintArray out)
{
    (void)cls;
    jsize max = (*env)->GetArrayLength(env, out) / 2;
    jint *o = (*env)->GetIntArrayElements(env, out, NULL);
    if (!o) return 0;
    int n = app_traffic_cells(cell_lon, cell_lat, ahead_m, margin_m, (int32_t *)o, (int)max);
    (*env)->ReleaseIntArrayElements(env, out, o, 0);
    return n;
}

JNIEXPORT jobjectArray JNICALL FN(nStats)(JNIEnv *env, jclass cls)
{
    (void)cls;
    char L[APP_STAT_LINES][APP_STAT_LEN];
    app_stats(L);
    rows r = {L[0], APP_STAT_LEN};
    return jstrs(env, APP_STAT_LINES, row_at, &r);
}

JNIEXPORT jstring JNICALL FN(nErrText)(JNIEnv *env, jclass cls, jint e)
{
    (void)cls;
    return jstr(env, app_err_text(e));
}

JNIEXPORT jstring JNICALL FN(nDriverVersion)(JNIEnv *env, jclass cls)
{
    (void)cls;
    return jstr(env, MM_DRIVER_VERSION);
}
