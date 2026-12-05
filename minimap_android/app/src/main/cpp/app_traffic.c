/*
 * App core: traffic events. See app_core.h and app_internal.h.
 */
#include "app_internal.h"

/* ---------------------------------------------------------------- traffic */
/* The events as lines in world units (2^32, mm_lonlat_to_world), with their boxes for a
 * quick test against the view. */
typedef struct {
    uint32_t first, n;                 /* points in T_pt */
    uint32_t x0, y0, x1, y1;           /* box */
    uint8_t closed;
    uint8_t shown;                     /* on the route, or a route was moved away from it */
} tevent;
static tevent T_ev[APP_TRAFFIC_EVENTS];
static uint32_t T_pt[APP_TRAFFIC_POINTS][2];

/* The events on the roads, for the route search (mm_route_opts.event/edge) and the look
 * ahead: an event's segments lie together (first, n). */
static mm_route_edge T_edge[APP_TRAFFIC_EDGES];
static mm_route_event T_rev[APP_TRAFFIC_EVENTS];
static int T_src[APP_TRAFFIC_EVENTS];            /* the drawn event (T_ev) of each, -1 = none */
static double T_rline[2 * APP_TRAFFIC_POINTS];   /* a line reversed */

/* An event is known by its first segment: the same message matched again (a new list from
 * the service) gives the same one. */
typedef struct { int32_t ax, ay, bx, by; } tkey;
#define T_KEYS 32
static tkey T_declined[T_KEYS], T_said[T_KEYS];   /* not offered again; announced */
static int T_ndeclined, T_nsaid;
static tkey T_offer;                              /* the event a new route is offered for */
static tkey T_moved[APP_TRAFFIC_SHOW];            /* events a route was moved away from: shown */
static int T_nmoved;

static tkey key_of(unsigned ev)
{
    const mm_route_edge *e = &T_edge[T_rev[ev].first];
    tkey k = {e->ax, e->ay, e->bx, e->by};
    return k;
}

static int key_eq(tkey a, tkey b) { return a.ax == b.ax && a.ay == b.ay && a.bx == b.bx && a.by == b.by; }

static int key_in(const tkey *set, int n, tkey k)
{
    for (int i = 0; i < n; i++)
        if (key_eq(set[i], k)) return 1;
    return 0;
}

/* into a set of at most cap keys: the oldest goes when it is full */
static void key_add(tkey *set, int *n, int cap, tkey k)
{
    if (key_in(set, *n, k)) return;
    if (*n == cap) {
        memmove(set, set + 1, (size_t)(cap - 1) * sizeof *set);
        (*n)--;
    }
    set[(*n)++] = k;
}

/* the route is cleared: the events it was moved away from are no longer shown */
void traffic_unshow(void) { T_nmoved = 0; }

void traffic_forget(void)
{
    T_ndeclined = T_nsaid = 0;
    T_nmoved = 0;
    S.offer = 0;
    S.traffic_auto = 0;
}

/* A jam's speed in percent of its road's: the road's class (at the middle of the line) gives
 * the time without the jam, the service the delay. */
static uint8_t jam_pct(const double *ll, int np, int32_t delay_s, float length_m, float matched_m)
{
    static const uint8_t speed[MM_CLASS_COUNT] = MM_ROUTE_SPEED_KMH;
    mm_nav_fix fx = {ll[2 * (np / 2)], ll[2 * (np / 2) + 1], -1.0f, -1.0f, 0};
    mm_nav_pos pos;
    int cls = MM_PRIMARY;
    if (mm_nav_snap(S.mp, S.n_maps, &fx, NULL, S.cache.size ? &S.cache : NULL, &pos) == MM_OK &&
        pos.road.cls < MM_CLASS_COUNT && speed[pos.road.cls])
        cls = pos.road.cls;
    float len = length_m > 0.0f && isfinite(length_m) ? length_m : matched_m;   /* the service's, if it is one */
    float free_s = len / (speed[cls] / 3.6f);
    if (delay_s <= 0 || !(free_s > 0.0f)) return 99;
    float pct = 100.0f * free_s / (free_s + (float)delay_s);
    return !(pct >= 1.0f) ? 1 : (pct > 99.0f ? 99 : (uint8_t)(pct + 0.5f));
}

/* The segments of one line, at T_edge[ne] and T_rev[nv]; how many (0 = not on the roads).
 * A line longer than max_m (more than 0) is not looked for: -1, with its length in line_m
 * as for every line the driver measured (else 0). */
static int match_line(const double *ll, int np, int closed, int ne, int nv, float max_m, float *matched,
                      float *line_m)
{
    mm_nav_match_opts mo = {0};
    mo.min_part = closed ? 0.0f : 0.5f;        /* a closure: from junction to junction */
    mo.max_m = max_m;
    mm_nav_match res = {0};
    memset(&T_rev[nv], 0, sizeof T_rev[nv]);
    *line_m = 0.0f;
    int e = mm_nav_match_line(S.mp, S.n_maps, ll, np, &mo, S.cache.size ? &S.cache : NULL, T_edge + ne,
                              APP_TRAFFIC_EDGES - ne, &T_rev[nv], &res);
    if (e != MM_OK && e != MM_E_LIMIT) return 0;
    *line_m = res.line_m;
    if (e == MM_E_LIMIT && res.n == 0 && res.line_m > max_m) return -1;
    int k = res.n < APP_TRAFFIC_EDGES - ne ? res.n : APP_TRAFFIC_EDGES - ne;
    if (k <= 0 || res.matched_m < APP_MATCH_PART * res.line_m) return 0;
    T_rev[nv].n = (uint16_t)k;
    *matched = res.matched_m;
    return k;
}

static uint64_t fnv(uint64_t h, const void *p, size_t n)
{
    const uint8_t *b = (const uint8_t *)p;
    for (size_t i = 0; i < n; i++) h = (h ^ b[i]) * 1099511628211ull;
    return h;
}

#define T_HASH0 1469598103934665603ull            /* of no event on the roads */
static uint64_t T_hash;

/* The maps are closed: the road segments of the events were theirs, and so is everything
 * remembered by a segment. The events stay stored as lines (not shown without a route); they
 * are put on the roads again when they are given again, and count as news then. */
void traffic_off_roads(void)
{
    S.n_tev = S.n_tedge = 0;
    S.ropt.event = NULL;
    S.ropt.edge = NULL;
    S.ropt.n_event = S.ropt.n_edge = 0;
    if (T_hash != T_HASH0) {
        T_hash = T_HASH0;
        S.traffic_gen++;
    }
    traffic_forget();
}

/* The route's box and the distance APP_TRAFFIC_NEAR_M in world units, for near_route() */
static struct { int ok; int64_t x0, y0, x1, y1, m; } T_near;

static void near_setup(void)
{
    const mm_route *r = &S.route;
    T_near.ok = r->n && S.route_err == MM_OK;
    if (!T_near.ok) return;
    int sh = 32 - r->coord_bits;
    double lon, lat;
    mm_world_to_lonlat((uint32_t)r->pt[0].x << sh, (uint32_t)r->pt[0].y << sh, &lon, &lat);
    T_near.m = (int64_t)(APP_TRAFFIC_NEAR_M / core_unit_m(32, lat));
    T_near.x0 = T_near.y0 = INT64_MAX;
    T_near.x1 = T_near.y1 = INT64_MIN;
    for (uint32_t i = 0; i < r->n; i++) {
        int64_t x = (int64_t)((uint32_t)r->pt[i].x << sh), y = (int64_t)((uint32_t)r->pt[i].y << sh);
        if (x < T_near.x0) T_near.x0 = x;
        if (x > T_near.x1) T_near.x1 = x;
        if (y < T_near.y0) T_near.y0 = y;
        if (y > T_near.y1) T_near.y1 = y;
    }
}

/* Does a point of the route lie within the distance of the line's box (lon/lat points)?
 * A box test: the distance is measured along x and y, and the route by its points. */
static int near_route(const double *ll, uint32_t np)
{
    if (!T_near.ok) return 0;
    int64_t x0 = INT64_MAX, y0 = INT64_MAX, x1 = INT64_MIN, y1 = INT64_MIN;
    for (uint32_t j = 0; j < np; j++) {
        uint32_t wx, wy;
        mm_lonlat_to_world(ll[2 * j], ll[2 * j + 1], &wx, &wy);
        if (wx < x0) x0 = wx;
        if (wx > x1) x1 = wx;
        if (wy < y0) y0 = wy;
        if (wy > y1) y1 = wy;
    }
    x0 -= T_near.m; y0 -= T_near.m; x1 += T_near.m; y1 += T_near.m;
    if (x1 < T_near.x0 || x0 > T_near.x1 || y1 < T_near.y0 || y0 > T_near.y1) return 0;
    const mm_route *r = &S.route;
    int sh = 32 - r->coord_bits;
    for (uint32_t i = 0; i < r->n; i++) {
        int64_t x = (int64_t)((uint32_t)r->pt[i].x << sh), y = (int64_t)((uint32_t)r->pt[i].y << sh);
        if (x >= x0 && x <= x1 && y >= y0 && y <= y1) return 1;
    }
    return 0;
}

static float dist_to(uint32_t i, int32_t x, int32_t y)
{
    const mm_route_pt *p = S.route.pt;
    return (float)hypot((double)p[i].x - x, (double)p[i].y - y);
}

/* Does the route drive the road from (ax, ay) to (bx, by), of length len (file units)? As
 * mm_nav_route_ahead counts it: it passes A, then B within the road's length. The route's
 * first and last pieces begin and end inside a road: there it counts if the start lies
 * between A and B (the route reaches B before A, close enough), or the goal does. */
static int road_on_route(int32_t ax, int32_t ay, int32_t bx, int32_t by, float len)
{
    const mm_route *r = &S.route;
    const mm_route_pt *p = r->pt;
    float lim = len * 1.02f + 3.0f;    /* the route's chords are not longer than the road */
    float acc = 0.0f;
    for (uint32_t j = 1; j < r->n; j++) {                       /* the start inside it */
        acc += dist_to(j - 1, p[j].x, p[j].y);
        if (acc > lim || (p[j].x == ax && p[j].y == ay)) break;
        if (p[j].x == bx && p[j].y == by) {
            if (acc + dist_to(0, ax, ay) <= lim) return 1;
            break;
        }
    }
    for (uint32_t i = 0; i < r->n; i++) {
        if (p[i].x != ax || p[i].y != ay) continue;
        acc = 0.0f;
        for (uint32_t j = i + 1; j < r->n; j++) {
            acc += dist_to(j - 1, p[j].x, p[j].y);
            if (acc > lim) break;
            if (p[j].x == bx && p[j].y == by) return 1;
            if (j == r->n - 1 && acc + dist_to(j, bx, by) <= lim) return 1;   /* the goal inside it */
        }
    }
    return 0;
}

/* is one of the segments of event ev (T_rev, T_edge) on the route, in its direction? */
static int on_route(int ev)
{
    const mm_route *r = &S.route;
    if (!r->n || !r->pt || S.route_err != MM_OK) return 0;
    const mm_route_event *v = &T_rev[ev];
    const mm_rect *b = &v->box;
    int near = 0;                      /* no route point in its box: none of its segments is on it */
    for (uint32_t i = 0; i < r->n && !near; i++)
        near = r->pt[i].x >= b->x0 && r->pt[i].x <= b->x1 && r->pt[i].y >= b->y0 && r->pt[i].y <= b->y1;
    if (!near) return 0;
    for (unsigned j = 0; j < v->n; j++) {
        const mm_route_edge *g = &T_edge[v->first + j];
        if (road_on_route(g->ax, g->ay, g->bx, g->by, g->len)) return 1;
        if (g->both && road_on_route(g->bx, g->by, g->ax, g->ay, g->len)) return 1;
    }
    return 0;
}

/* event ev is shown from now on, wherever the route goes (until new ends, or no route) */
static void show_moved(int ev)
{
    if (ev >= 0 && ev < S.n_tev) key_add(T_moved, &T_nmoved, APP_TRAFFIC_SHOW, key_of((unsigned)ev));
}

/* Which events the map shows: those on the route, and those a route was moved away from;
 * without a route none. All stay stored and on the roads for the route search. */
void traffic_show(void)
{
    for (int i = 0; i < S.n_traffic; i++) T_ev[i].shown = 0;
    S.n_shown = 0;
    if (!S.route.n || S.route_err != MM_OK) return;
    for (int v = 0; v < S.n_tev; v++) {
        int k = T_src[v];
        if (k < 0 || T_ev[k].shown) continue;
        if (key_in(T_moved, T_nmoved, key_of((unsigned)v)) || on_route(v)) {
            T_ev[k].shown = 1;
            S.n_shown++;
        }
    }
}

int app_traffic_set(const app_event *in, int n)
{
    int k = 0, nv = 0, ne = 0;
    uint32_t used = 0;
    uint64_t h = T_HASH0;
    float room_m = APP_TRAFFIC_TOTAL_M;        /* what the lines to come may still be long */
    S.n_unmatched = S.n_far = S.n_over = 0;
    near_setup();
    for (int i = 0; i < n; i++) {
        uint32_t np = in[i].n_pts > 0 && in[i].line ? (uint32_t)in[i].n_pts : 0;
        if (np < 2) continue;
        const double *ll = in[i].line;
        const uint8_t closed = in[i].closed ? 1 : 0;
        int ok = 1;
        for (uint32_t j = 0; j < np && ok; j++) ok = core_is_pos(ll[2 * j], ll[2 * j + 1]);
        if (!ok) continue;                     /* a line with a number that is none */
        /* drawn */
        int di = -1;
        if (k < APP_TRAFFIC_EVENTS && used + np <= APP_TRAFFIC_POINTS) {
            di = k;
            tevent *e = &T_ev[k++];
            e->first = used;
            e->n = np;
            e->closed = closed;
            e->shown = 0;
            e->x0 = e->y0 = UINT32_MAX;
            e->x1 = e->y1 = 0;
            for (uint32_t j = 0; j < np; j++) {
                uint32_t *p = T_pt[used + j];
                mm_lonlat_to_world(ll[2 * j], ll[2 * j + 1], &p[0], &p[1]);
                if (p[0] < e->x0) e->x0 = p[0];
                if (p[0] > e->x1) e->x1 = p[0];
                if (p[1] < e->y0) e->y0 = p[1];
                if (p[1] > e->y1) e->y1 = p[1];
            }
            used += np;
        }
        /* on the roads: as given, else reversed (the service does not say which way its
         * lines run; on a road with two carriageways only one way fits) */
        if (!S.n_maps) continue;
        if (!near_route(ll, np)) {
            S.n_far++;
            continue;
        }
        if (nv >= APP_TRAFFIC_EVENTS || ne >= APP_TRAFFIC_EDGES) {
            S.n_unmatched++;
            continue;
        }
        float matched = 0.0f, line_m = 0.0f, rline_m;
        int m = room_m > 0.0f ? match_line(ll, (int)np, closed, ne, nv, room_m, &matched, &line_m) : -1;
        if (m < 0) {                           /* longer than what is left: a shorter one may still fit */
            S.n_over++;
            continue;
        }
        room_m -= line_m;                      /* (once: as given and reversed it is one line) */
        if (!m && np <= APP_TRAFFIC_POINTS) {
            for (uint32_t j = 0; j < np; j++) {
                T_rline[2 * j] = ll[2 * (np - 1 - j)];
                T_rline[2 * j + 1] = ll[2 * (np - 1 - j) + 1];
            }
            m = match_line(T_rline, (int)np, closed, ne, nv, 0.0f, &matched, &rline_m);
        }
        if (m <= 0) {
            S.n_unmatched++;
            continue;
        }
        mm_route_event *ev = &T_rev[nv];
        ev->first = (uint16_t)ne;
        T_src[nv] = di;
        ev->speed_pct = closed ? 0 : jam_pct(ll, (int)np, in[i].delay_s, in[i].length_m, matched);
        for (int j = 0; j < m; j++) {
            const mm_route_edge *g = &T_edge[ne + j];
            int32_t v[5] = {g->ax, g->ay, g->bx, g->by, g->both};
            h = fnv(h, v, sizeof v);
        }
        h = fnv(h, &ev->speed_pct, 1);
        ne += m;
        nv++;
    }
    S.n_traffic = k;
    S.traffic_pts = used;
    S.n_tev = nv;
    S.n_tedge = ne;
    S.traffic_m = APP_TRAFFIC_TOTAL_M - room_m;
    S.ropt.event = nv ? T_rev : NULL;
    S.ropt.edge = nv ? T_edge : NULL;
    S.ropt.n_event = (uint16_t)nv;
    S.ropt.n_edge = (uint16_t)ne;
    /* the same events again (a refresh without news) change nothing for the route */
    if (h != T_hash) {
        T_hash = h;
        S.traffic_gen++;
    }
    traffic_show();
    return k;
}

int app_traffic_check_route(void)
{
    if (!S.route.n || S.route_err != MM_OK || !S.ropt.n_event || S.route_traffic_gen == S.traffic_gen) return 0;
    if (S.follow.joined || S.traffic_auto >= APP_TRAFFIC_AUTO) return 0;   /* driven: the offer decides */
    mm_nav_ahead a;
    if (mm_nav_route_ahead(&S.follow, &S.route, T_rev, S.ropt.n_event, T_edge, S.ropt.n_edge, NULL, &a) != MM_OK ||
        (a.closed_m < 0.0f && a.slow_m < 0.0f))
        return 0;                                   /* nothing of it on the route */
    S.traffic_auto++;
    for (int v = 0; v < S.n_tev; v++)
        if (on_route(v)) show_moved(v);           /* the route moves away from them */
    return app_route() == MM_OK;
}

void app_set_jam_areas(int on)
{
    S.jam_areas = on ? 1 : 0;
}

void app_traffic_cancel(void)
{
    if (!S.offer) return;
    key_add(T_declined, &T_ndeclined, T_KEYS, T_offer);
    S.offer = 0;
}

float app_left_s(void)
{
    if (!S.have_prog || !S.route.n) return -1.0f;
    float left = S.prog.left_s;
    if (S.route.time_s > 0.0f) left *= 1.0f - S.route.delay_s / S.route.time_s;
    return left + (S.have_ahead ? S.ahead.delay_s : 0.0f);
}

/* After the fix was put on the route (see app_core.h). The text to say goes to 'say'. */
void traffic_step(const mm_nav_fix *f, int *out, char *say, size_t cap)
{
    S.have_ahead = 0;
    if (!S.ropt.n_event || !(S.prog.flags & MM_NAV_ON_ROUTE) ||
        mm_nav_route_ahead(&S.follow, &S.route, T_rev, S.ropt.n_event, T_edge, S.ropt.n_edge, NULL, &S.ahead) != MM_OK) {
        S.offer = 0;
        return;
    }
    S.have_ahead = 1;
    const mm_nav_ahead *a = &S.ahead;
    char where[32], delay[32];
    if (S.offer) {
        int still = S.offer_closed ? a->closed_m >= 0.0f : (a->slow_m >= 0.0f && a->delay_s > APP_JAM_REROUTE_S);
        if (!still) {
            S.offer = 0;
            return;
        }
        if (f->time_ms < S.offer_until_ms) return;
        /* the offer stood: a new route from here, with the events */
        int closed = S.offer_closed;
        tkey k = key_of(closed ? a->closed_event : a->slow_event);
        show_moved(closed ? a->closed_event : a->slow_event);   /* the route moves away from it */
        S.offer = 0;
        S.handled_gen = S.traffic_gen;
        S.from_fix = 1;
        S.traffic_reroutes++;
        if (app_route() != MM_OK) return;
        core_follow_route(f);
        *out |= APP_FIX_REROUTED;
        S.have_ahead = 0;
        if (S.have_prog && mm_nav_route_ahead(&S.follow, &S.route, T_rev, S.ropt.n_event, T_edge, S.ropt.n_edge, NULL,
                                              &S.ahead) == MM_OK) {
            S.have_ahead = 1;
            unsigned ev = closed ? a->closed_event : a->slow_event;
            if ((closed ? a->closed_m : a->slow_m) >= 0.0f && key_eq(key_of(ev), k)) {
                /* the search found no way round: the same road, and no summary of a "new" route */
                key_add(T_declined, &T_ndeclined, T_KEYS, k);
                S.ann_gen = S.route_gen;
                text_put(say, cap, TXT_SAY_NO_WAY_ROUND, NULL, NULL, NULL);
            }
        }
        return;
    }
    /* the events changed since the route was searched: is there reason for a new route? */
    if (S.traffic_gen != S.route_traffic_gen && S.traffic_gen != S.handled_gen) {
        int closed = a->closed_m >= 0.0f && !key_in(T_declined, T_ndeclined, key_of(a->closed_event));
        int jam = !closed && a->slow_m >= 0.0f && a->delay_s > APP_JAM_REROUTE_S &&
                  !key_in(T_declined, T_ndeclined, key_of(a->slow_event));
        if (closed || jam) {
            S.offer = 1;
            S.offer_closed = (uint8_t)closed;
            S.offer_until_ms = f->time_ms + APP_REROUTE_WAIT_MS;
            T_offer = key_of(closed ? a->closed_event : a->slow_event);
            key_add(T_said, &T_nsaid, T_KEYS, T_offer);
            text_dist(closed ? a->closed_m : a->slow_m, 1, where, sizeof where);
            text_minutes(a->delay_s, delay, sizeof delay);
            /* "Road closed ahead in 2 kilometres. New route in 10 seconds." */
            char what[120], when[60], secs[16];
            text_put(what, sizeof what, closed ? TXT_SAY_CLOSED_AHEAD : TXT_SAY_JAM_AHEAD, where, delay, NULL);
            snprintf(secs, sizeof secs, "%d", APP_REROUTE_WAIT_MS / 1000);
            text_put(when, sizeof when, TXT_SAY_NEW_ROUTE_IN, secs, NULL, NULL);
            snprintf(say, cap, "%s %s", what, when);
            return;
        }
    }
    /* every closure and every jam on the route ahead, once */
    if (a->closed_m >= 0.0f && !key_in(T_said, T_nsaid, key_of(a->closed_event))) {
        key_add(T_said, &T_nsaid, T_KEYS, key_of(a->closed_event));
        text_dist(a->closed_m, 1, where, sizeof where);
        text_put(say, cap, TXT_SAY_CLOSED_AHEAD, where, NULL, NULL);
    } else if (a->slow_m >= 0.0f && !key_in(T_said, T_nsaid, key_of(a->slow_event))) {
        key_add(T_said, &T_nsaid, T_KEYS, key_of(a->slow_event));
        text_dist(a->slow_m, 1, where, sizeof where);
        text_minutes(a->delay_s, delay, sizeof delay);
        text_put(say, cap, TXT_SAY_JAM_AHEAD, where, delay, NULL);
    }
}

/* Liang-Barsky: the part of the line inside 0..xmax, 0..ymax; 0 = none */
static int clip_line(double *x0, double *y0, double *x1, double *y1, double xmax, double ymax)
{
    double t0 = 0.0, t1 = 1.0, dx = *x1 - *x0, dy = *y1 - *y0;
    double p[4] = {-dx, dx, -dy, dy}, q[4] = {*x0, xmax - *x0, *y0, ymax - *y0};
    for (int i = 0; i < 4; i++) {
        if (p[i] == 0.0) {
            if (q[i] < 0.0) return 0;
            continue;
        }
        double t = q[i] / p[i];
        if (p[i] < 0.0) {
            if (t > t1) return 0;
            if (t > t0) t0 = t;
        } else {
            if (t < t0) return 0;
            if (t < t1) t1 = t;
        }
    }
    double ax = *x0 + t0 * dx, ay = *y0 + t0 * dy;
    *x1 = *x0 + t1 * dx;
    *y1 = *y0 + t1 * dy;
    *x0 = ax;
    *y0 = ay;
    return 1;
}

/* Jams, then closures over them, narrower than the route, so that the route still shows
 * around an event on it. */
void traffic_draw(const mm_view *v, const mm_draw *d)
{
    S.traffic_lines = 0;
    if (!S.n_traffic) return;
    uint32_t cx, cy;
    mm_lonlat_to_world(v->lon, v->lat, &cx, &cy);
    double ppu = pow(2.0, v->zoom - 24.0), hw = v->width * 0.5, hh = v->height * 0.5;
    double mx = (hw + 8.0) / ppu, my = (hh + 8.0) / ppu;     /* the view, in world units */
    float mpp = mm_view_mpp(v);
    float f = 1.6f / powf(mpp > 0.01f ? mpp : 0.01f, 0.6f);  /* as the route's width */
    f = f < 0.18f ? 0.18f : (f > 1.4f ? 1.4f : f);
    float w = 4.0f * f < 2.0f ? 2.0f : 4.0f * f;
    for (int closed = 0; closed < 2; closed++) {
        mm_style st = {(uint8_t)(closed ? APP_CLASS_CLOSED : APP_CLASS_JAM), MM_PASS_FILL, w};
        for (int i = 0; i < S.n_traffic; i++) {
            const tevent *e = &T_ev[i];
            if (!e->shown || e->closed != closed) continue;
            if ((double)e->x1 - cx < -mx || (double)e->x0 - cx > mx || (double)e->y1 - cy < -my ||
                (double)e->y0 - cy > my)
                continue;
            double lx = 0.0, ly = 0.0;
            for (uint32_t j = 0; j < e->n; j++) {
                const uint32_t *p = T_pt[e->first + j];
                double x = ((double)p[0] - cx) * ppu + hw, y = ((double)p[1] - cy) * ppu + hh;
                double x0 = lx, y0 = ly, x1 = x, y1 = y;
                if (j && clip_line(&x0, &y0, &x1, &y1, 2.0 * hw - 1.0, 2.0 * hh - 1.0)) {
                    d->line(d->user, (int16_t)lround(x0), (int16_t)lround(y0), (int16_t)lround(x1),
                            (int16_t)lround(y1), &st);
                    S.traffic_lines++;
                }
                lx = x;
                ly = y;
            }
        }
    }
}

/* the cells within the margin around one point, each once */
static int add_cells(double lon, double lat, double mlon, double mlat, double cell_lon, double cell_lat,
                     int32_t *out, int n, int max)
{
    int32_t x0 = (int32_t)floor((lon - mlon + 180.0) / cell_lon), x1 = (int32_t)floor((lon + mlon + 180.0) / cell_lon);
    int32_t y0 = (int32_t)floor((lat - mlat + 90.0) / cell_lat), y1 = (int32_t)floor((lat + mlat + 90.0) / cell_lat);
    for (int32_t y = y0; y <= y1; y++)
        for (int32_t x = x0; x <= x1; x++) {
            int k = 0;
            while (k < n && (out[2 * k] != x || out[2 * k + 1] != y)) k++;
            if (k < n) continue;
            if (n >= max) return n;
            out[2 * n] = x;
            out[2 * n + 1] = y;
            n++;
        }
    return n;
}

int app_traffic_cells(double cell_lon, double cell_lat, float ahead_m, float margin_m, int32_t *out, int max)
{
    const mm_route *r = &S.route;
    if (!r->n || S.route_err || max <= 0) return 0;
    /* cells from 0.001 degrees (their numbers fit 32 bits), a margin up to 100 km */
    if (!(cell_lon >= 0.001 && cell_lon <= 360.0) || !(cell_lat >= 0.001 && cell_lat <= 180.0)) return 0;
    if (!(ahead_m >= 0.0f) || !(margin_m >= 0.0f)) return 0;
    if (margin_m > 100000.0f) margin_m = 100000.0f;
    uint32_t i = 0;
    const mm_nav_route *f = &S.follow;
    if (f->joined && f->pt == r->pt && f->n == r->n && f->seg > 1 && f->seg < r->n) i = f->seg - 1;
    int sh = 32 - r->coord_bits;
    double mlat = margin_m / 110540.0, step = margin_m > 200.0f ? margin_m : 200.0f;
    double lon0, lat0;
    mm_world_to_lonlat((uint32_t)r->pt[i].x << sh, (uint32_t)r->pt[i].y << sh, &lon0, &lat0);
    double mlon = margin_m / (111320.0 * cos(lat0 * M_PI / 180.0));
    int n = add_cells(lon0, lat0, mlon, mlat, cell_lon, cell_lat, out, 0, max);
    float done = 0.0f;
    for (i++; i < r->n && done < ahead_m && n < max; i++) {
        double lon1, lat1;
        mm_world_to_lonlat((uint32_t)r->pt[i].x << sh, (uint32_t)r->pt[i].y << sh, &lon1, &lat1);
        float d = core_metres(lon0, lat0, lon1, lat1);
        int k = (int)(d / step) + 1;   /* points along it, no further apart than the margin */
        for (int j = 1; j <= k; j++) {
            double t = (double)j / k;
            n = add_cells(lon0 + t * (lon1 - lon0), lat0 + t * (lat1 - lat0), mlon, mlat, cell_lon, cell_lat, out,
                          n, max);
        }
        done += d;
        lon0 = lon1;
        lat0 = lat1;
    }
    return n;
}
