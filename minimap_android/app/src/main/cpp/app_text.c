/*
 * App core: the words. Every text a user reads or hears is in app_texts.h; here is how they
 * are put together (turn directions, distances, announcements) and when they are said.
 * See app_core.h and app_internal.h.
 */
#include "app_internal.h"

/* ---------------------------------------------------------------- the texts */
static const char *const texts[TXT_COUNT] = {
#define T(id, english) english,
    APP_TEXTS(T)
#undef T
};

const char *text(text_id id)
{
    return (unsigned)id < TXT_COUNT ? texts[id] : "";
}

size_t text_put(char *out, size_t cap, text_id id, const char *a, const char *b, const char *c)
{
    const char *arg[3] = {a, b, c};
    size_t n = 0;
    if (!cap) return 0;
    for (const char *p = text(id); *p; p++) {
        const char *part = p;
        size_t len = 1;
        if (p[0] == '{' && p[1] >= '0' && p[1] <= '2' && p[2] == '}') {
            part = arg[p[1] - '0'] ? arg[p[1] - '0'] : "";
            len = strlen(part);
            p += 2;
        }
        if (len > cap - 1 - n) len = cap - 1 - n;      /* cut at the end of the room */
        memcpy(out + n, part, len);
        n += len;
    }
    out[n] = 0;
    return n;
}

/* a whole number as text, for a place in a text */
static const char *num(long v, char *b, size_t cap)
{
    snprintf(b, cap, "%ld", v);
    return b;
}

const char *app_err_text(int e)
{
    switch (e) {
    case MM_OK: return text(TXT_ERR_OK);
    case MM_E_IO: return text(TXT_ERR_IO);
    case MM_E_FORMAT: return text(TXT_ERR_FORMAT);
    case MM_E_VERSION: return text(TXT_ERR_VERSION);
    case MM_E_FLAGS: return text(TXT_ERR_FLAGS);
    case MM_E_CRC: return text(TXT_ERR_CRC);
    case MM_E_NOTILE: return text(TXT_ERR_NOTILE);
    case MM_E_LIMIT: return text(TXT_ERR_LIMIT);
    case MM_E_NOROAD: return text(TXT_ERR_NOROAD);
    case MM_E_NOROUTE: return text(TXT_ERR_NOROUTE);
    case MM_E_STOPPED: return text(TXT_ERR_STOPPED);
    case APP_E_NOMAP: return text(TXT_ERR_NOMAP);
    case APP_E_NOFIX: return text(TXT_ERR_NOFIX);
    case APP_E_NOENDS: return text(TXT_ERR_NOENDS);
    default: return text(TXT_ERR_OTHER);
    }
}

void text_error(int e, char *out, size_t cap)
{
    char n[16];
    text_put(out, cap, TXT_MAP_ERROR, num(e, n, sizeof n), app_err_text(e), NULL);
}

/* ---------------------------------------------------------------- turn directions
 * The driver reports the next manoeuvre as a type and numbers (mm_nav_progress.next); the
 * words and the timing of announcements are the application's, for the screen and for
 * speech (Android's text to speech reads app_state.say). */

/* the country of the map of the last text made for speech: that of the announcement, once
 * the text is said (say_country) */
static char s_name_country[3];

void text_road_label(int map, int32_t name, int speech, char *out, size_t cap)
{
    out[0] = 0;
    if (name < 0 || map < 0 || map >= S.n_maps) return;
    char buf[MM_NAME_MAX];
    if (mm_name(&S.maps[map], (uint32_t)name, buf, sizeof buf) < 0) return;
    char *ref = strchr(buf, 0x1f);
    if (ref) *ref++ = 0;
    if (!speech) {
        if (!ref || !*ref) snprintf(out, cap, "%s", buf);
        else if (!buf[0]) snprintf(out, cap, "%s", ref);
        else snprintf(out, cap, "%s (%s)", buf, ref);
        core_clean_name(out);
        return;
    }
    /* spoken: the name, or the number of a road without one, between the two marks that
     * tell the voice where the map's own language begins and ends. A byte of the map that
     * could be taken for a mark becomes a space. */
    char *what = buf[0] ? buf : ref;
    if (!what || !*what) return;
    for (char *c = what; *c; c++)
        if ((unsigned char)*c < 0x20) *c = ' ';
    snprintf(out, cap, "%c%s%c", APP_SAY_NAME, what, APP_SAY_NAME_END);
    snprintf(s_name_country, sizeof s_name_country, "%s", S.maps[map].country);
}

/* "1st", "2nd", "3rd", "4th", "11th", "21st": which of the four texts is English's rule */
static const char *ordinal(unsigned n, char *b, size_t cap)
{
    char d[16];
    text_id id = (n % 100 >= 11 && n % 100 <= 13) ? TXT_ORDINAL_N : n % 10 == 1 ? TXT_ORDINAL_1 :
                 n % 10 == 2 ? TXT_ORDINAL_2 : n % 10 == 3 ? TXT_ORDINAL_3 : TXT_ORDINAL_N;
    text_put(b, cap, id, num((long)n, d, sizeof d), NULL, NULL);
    return b;
}

/* "turn right onto Reeperbahn", in lower case; "" for no manoeuvre */
static void instruction(const mm_nav_manoeuvre *m, int speech, char *out, size_t cap)
{
    char name[MM_NAME_MAX + 16], ord[16], go[120];
    text_road_label(m->map, m->name, speech, name, sizeof name);
    int onto = name[0] != 0;
    int left = m->side < 0, right = m->side > 0;
    text_id id;
    out[0] = 0;
    switch (m->type) {
    case MM_NAV_ARRIVE: text_put(out, cap, TXT_GO_ARRIVE, NULL, NULL, NULL); return;
    case MM_NAV_TURN_SLIGHT: id = left ? TXT_GO_TURN_SLIGHT_LEFT : right ? TXT_GO_TURN_SLIGHT_RIGHT : TXT_GO_TURN; break;
    case MM_NAV_TURN: id = left ? TXT_GO_TURN_LEFT : right ? TXT_GO_TURN_RIGHT : TXT_GO_TURN; break;
    case MM_NAV_TURN_SHARP: id = left ? TXT_GO_TURN_SHARP_LEFT : right ? TXT_GO_TURN_SHARP_RIGHT : TXT_GO_TURN; break;
    case MM_NAV_KEEP: id = left ? TXT_GO_KEEP_LEFT : right ? TXT_GO_KEEP_RIGHT : TXT_GO_KEEP_STRAIGHT; break;
    case MM_NAV_EXIT: id = left ? TXT_GO_EXIT_LEFT : right ? TXT_GO_EXIT_RIGHT : TXT_GO_EXIT; break;
    case MM_NAV_JOIN:
        if (onto) text_put(out, cap, TXT_GO_JOIN, name, NULL, NULL);
        else text_put(out, cap, TXT_GO_JOIN_MAIN, NULL, NULL, NULL);
        return;
    case MM_NAV_ROUNDABOUT: id = m->exit ? TXT_GO_ROUNDABOUT_EXIT : TXT_GO_ROUNDABOUT; break;
    case MM_NAV_ROUNDABOUT_EXIT: id = m->exit <= 1 ? TXT_GO_NEXT_EXIT : TXT_GO_NTH_EXIT; break;
    case MM_NAV_NAME:
        text_put(out, cap, onto ? TXT_GO_CONTINUE_ONTO : TXT_GO_CONTINUE, name, NULL, NULL);
        return;
    default: return;
    }
    /* the number of the exit is used by the texts that have a place for it */
    text_put(go, sizeof go, id, ordinal(m->exit, ord, sizeof ord), NULL, NULL);
    if (onto) text_put(out, cap, TXT_GO_ONTO, go, name, NULL);
    else snprintf(out, cap, "%s", go);
}

/* A length or a time as a whole number for a text: one that is no number is 0, and none is
 * larger than ten million, which no text needs (the conversion of a larger value is not
 * defined in C, and the callers multiply by up to 50). */
static int whole(float v)
{
    return !(v > -1e7f) ? (v < 0.0f ? -10000000 : 0) : v < 1e7f ? (int)v : 10000000;
}

void text_dist(float d, int speech, char *out, size_t cap)
{
    char n[24];
    if (d >= 950.0f) {
        double km = floor(d / 100.0 + 0.5) / 10.0;
        int full = fabs(km - floor(km)) < 0.05;
        snprintf(n, sizeof n, full ? "%.0f" : "%.1f", km);
        char *point = strchr(n, '.');
        if (point) *point = text(TXT_DECIMAL_POINT)[0];
        text_put(out, cap, !speech ? TXT_SHOW_KM : full && km < 1.5 ? TXT_SAY_KM_ONE : TXT_SAY_KM, n, NULL, NULL);
    } else {
        int r = d < 100.0f ? whole(d / 10.0f + 0.5f) * 10 : whole(d / 50.0f + 0.5f) * 50;
        if (r < 10) r = 10;
        text_put(out, cap, speech ? TXT_SAY_M : TXT_SHOW_M, num(r, n, sizeof n), NULL, NULL);
    }
}

void text_minutes(float s, char *out, size_t cap)
{
    char n[16];
    int m = whole(s / 60.0f + 0.5f);
    if (m < 1) text_put(out, cap, TXT_SAY_UNDER_A_MINUTE, NULL, NULL, NULL);
    else text_put(out, cap, m == 1 ? TXT_SAY_MINUTE_ONE : TXT_SAY_MINUTES, num(m, n, sizeof n), NULL, NULL);
}

static void upper_first(char *s)
{
    if (s[0] >= 'a' && s[0] <= 'z') s[0] = (char)(s[0] - 'a' + 'A');
}

/* ---------------------------------------------------------------- announcements */
/* a sentence with a text of the map: the announcement's country is that map's */
static void say_country(const char *sentence)
{
    if (strchr(sentence, APP_SAY_NAME)) snprintf(S.say_country, sizeof S.say_country, "%s", s_name_country);
}

static void say(const char *sentence)
{
    snprintf(S.say, sizeof S.say, "%s", sentence);
    S.say_country[0] = 0;
    say_country(sentence);
    S.say_seq++;
}

/* one more sentence after what is said already; what does not fit is cut */
static void say_more(const char *sentence)
{
    size_t l = strlen(S.say);
    snprintf(S.say + l, sizeof S.say - l, " %s", sentence);
    say_country(sentence);
}

void text_say_add(uint32_t seq0, const char *sentence)
{
    if (S.say_seq == seq0) say(sentence);
    else say_more(sentence);
}

/* "In 300 metres, turn right onto Reeperbahn." ("Turn right ..." when it is very near) */
static void with_dist(const mm_nav_manoeuvre *m, char *out, size_t cap)
{
    char instr[200], dist[32];
    instruction(m, 1, instr, sizeof instr);
    if (m->dist_m < 20.0f) {
        upper_first(instr);
        text_put(out, cap, TXT_SAY_NOW, instr, NULL, NULL);
    } else {
        text_dist(m->dist_m, 1, dist, sizeof dist);
        text_put(out, cap, TXT_SAY_IN, dist, instr, NULL);
    }
}

/* After every fix on a route: a summary when the route is new, then each manoeuvre at the
 * far and at the near distance, arrival once. Only while the vehicle is on the route. */
void text_announce(int rerouted)
{
    const mm_nav_progress *p = &S.prog;
    const mm_nav_manoeuvre *m = &p->next;
    if (!(p->flags & MM_NAV_ON_ROUTE)) return;
    int new_route = S.ann_gen != S.route_gen;
    if (new_route) S.ann_arrived = 0;
    if (p->flags & MM_NAV_ARRIVED) {
        if (!S.ann_arrived) say(text(TXT_SAY_ARRIVED));
        S.ann_arrived = 1;
        S.ann_gen = S.route_gen;
        return;
    }
    int same = !new_route && m->type == S.ann_type && m->index == S.ann_index &&
               (m->type != MM_NAV_ROUNDABOUT_EXIT || m->exit == S.ann_exit);
    if (!same) {
        S.ann_gen = S.route_gen;
        S.ann_type = m->type;
        S.ann_index = m->index;
        S.ann_exit = m->exit;
        S.ann_far = S.ann_near = 0;
    }
    int fast = core_is_fast();
    float far = fast ? APP_FAR_FAST : APP_FAR_TOWN, near = fast ? APP_NEAR_FAST : APP_NEAR_TOWN;
    char next[260] = "";
    if (m->type != MM_NAV_NONE) with_dist(m, next, sizeof next);
    if (new_route) {
        /* "Route: 8.5 kilometres, 10 minutes." and the first manoeuvre */
        char len[32], time[32], n[16], sum[120];
        text_dist(S.route.length_m, 1, len, sizeof len);
        int min = whole(S.route.time_s / 60.0f + 0.5f);
        if (min < 1) min = 1;
        text_put(time, sizeof time, min == 1 ? TXT_SAY_MINUTE_ONE : TXT_SAY_MINUTES, num(min, n, sizeof n), NULL, NULL);
        text_put(sum, sizeof sum, rerouted ? TXT_SAY_NEW_ROUTE : TXT_SAY_ROUTE, len, time, NULL);
        say(sum);
        if (next[0]) say_more(next);
        S.ann_far = 1;
        S.ann_near = m->dist_m <= near;
        return;
    }
    if (m->type == MM_NAV_NONE) return;
    if (m->type == MM_NAV_ROUNDABOUT_EXIT) {
        /* on the roundabout the exit number counts down: only "take the next exit" */
        if (!S.ann_near && m->exit == 1) say(next);
        S.ann_near = S.ann_far = 1;
        return;
    }
    if (m->type == MM_NAV_ARRIVE) {
        /* only from afar: "You have arrived" follows close behind the near distance, and
         * right after a turn just before the goal (arrived = 30 m before it) */
        if (!S.ann_far && m->dist_m <= far && m->dist_m > 2.0f * MM_NAV_ARRIVE_M) say(next);
        S.ann_far = S.ann_near = 1;
        return;
    }
    if (!S.ann_near && m->dist_m <= near) {
        S.ann_near = S.ann_far = 1;
        say(next);
    } else if (!S.ann_far && m->dist_m <= far && m->type != MM_NAV_NAME) {
        S.ann_far = 1;
        say(next);
    }
}

void app_nav_text(char *instr, size_t icap, char *dist, size_t dcap, char *road, size_t rcap)
{
    instr[0] = dist[0] = road[0] = 0;
    if (!S.have_prog || !S.route.n) return;
    const mm_nav_progress *p = &S.prog;
    if (p->road < S.route.n_road)
        text_road_label(S.route.road[p->road].map, S.route.road[p->road].name, 0, road, rcap);
    if (p->flags & MM_NAV_ARRIVED) {
        text_put(instr, icap, TXT_SHOW_ARRIVED, NULL, NULL, NULL);
        return;
    }
    instruction(&p->next, 0, instr, icap);
    upper_first(instr);
    if (instr[0]) text_dist(p->next.dist_m, 0, dist, dcap);
}
