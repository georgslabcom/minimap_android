/*
 * App core, see app_core.h: the state, the cache, the maps, drawing, the route and GPS fixes.
 * Follows c/examples/sdl_demo.c of the minimap project: the same calls in the same order, so
 * that what the app shows can be compared with the emulator. How the files of the core share
 * the work: app_internal.h.
 */
#define _POSIX_C_SOURCE 200809L
#include "app_internal.h"

#include <fcntl.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

app_state S;

const app_state *app_get(void) { return &S; }

/* The route is given up (cleared, a new cache size, the maps closed): nothing of it is
 * followed, offered or shown any more. The ends stay as they are. */
static void route_drop(void)
{
    mm_route_release(&S.route, &S.cache);     /* its bytes go back to the cache */
    S.route_err = 0;
    S.route_tried = 0;
    S.have_prog = 0;
    S.offer = 0;
    S.have_ahead = 0;
    S.drove = 0;
    traffic_show();                    /* no route: no event shown, all still stored */
}

/* metres per unit of a grid of 2^bits units around the world, at a latitude: file units with
 * a map's coord_bits, world units with 32 */
double core_unit_m(int bits, double lat)
{
    return 40075016.686 * cos(lat * M_PI / 180.0) / ldexp(1.0, bits);
}

/* Numbers from outside (GPS, the traffic service, typed text, the screen) are checked where
 * they come in: a position is a longitude and a latitude on the map's world (the projection
 * ends at 85.05 degrees). The comparisons are false for "not a number" too. Nothing else
 * reaches the driver, which takes its scale from the latitude. */
int core_is_pos(double lon, double lat)
{
    return lon >= -180.0 && lon <= 180.0 && lat >= -APP_LAT_MAX && lat <= APP_LAT_MAX;
}

double core_now_ms(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec * 1000.0 + (double)t.tv_nsec / 1e6;
}

float core_metres(double lon0, double lat0, double lon1, double lat1)
{
    double kx = 111320.0 * cos(lat0 * M_PI / 180.0), ky = 110540.0;
    return (float)hypot((lon1 - lon0) * kx, (lat1 - lat0) * ky);
}

/* ---------------------------------------------------------------- cache */
int app_init(uint32_t cache_kb)
{
    if (cache_kb < 64) cache_kb = 64;
    if (cache_kb > APP_MAX_CACHE_KB) cache_kb = APP_MAX_CACHE_KB;
    if (!S.cache_buf) {
        S.cache_buf = malloc((size_t)APP_MAX_CACHE_KB * 1024u);
        if (!S.cache_buf) return -1;
    }
    route_drop();                      /* mm_cache_init gives up a route stored in the cache */
    S.cache_kb = cache_kb;
    mm_cache_init(&S.cache, S.cache_buf, cache_kb * 1024u);
    return 0;
}

/* ---------------------------------------------------------------- maps */
static const uint8_t *map_file(const char *path, size_t *len)
{
    int fd = open(path, O_RDONLY);
    if (fd < 0) return NULL;
    struct stat sb;
    if (fstat(fd, &sb) || sb.st_size <= 0 || (uint64_t)sb.st_size > 0xFFFFFFFFull) { close(fd); return NULL; }
    void *p = mmap(NULL, (size_t)sb.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (p == MAP_FAILED) return NULL;
    *len = (size_t)sb.st_size;
    return (const uint8_t *)p;
}

/* A map file in memory: the driver is told how long the mapping is (mm_io.size) and refuses
 * a file that was cut short, or whose header says more than there is, instead of reading
 * beyond its end. A length of 0 would mean "not known" to it; a mapping of more than 4 GiB
 * is given as 4 GiB, which no map exceeds. */
static int open_mapped(mm_map *m, const uint8_t *mem, size_t len)
{
    if (len == 0) return MM_E_FORMAT;
    mm_io mapped = {NULL, NULL, mem, len > UINT32_MAX ? UINT32_MAX : (uint32_t)len};
    return mm_open(m, &mapped);
}

static const char *base_name(const char *path)
{
    const char *s = strrchr(path, '/');
    return s ? s + 1 : path;
}

/* the answer for a map that is one: the region, APP_PART_SEP, "routing places addresses"; the
 * region with the map's country if the file says it ("hamburg, DE"). The region is free
 * text of the file: cleaned like a name. */
static void describe_map(const mm_map *m, char *msg, size_t cap)
{
    const char *has[3] = {(m->h.flags & MM_FLAG_JUNCTIONS) ? text(TXT_MAP_ROUTING) : "",
                          mm_has_places(m) ? text(TXT_MAP_PLACES) : "",
                          mm_has_addresses(m) ? text(TXT_MAP_ADDRESSES) : ""};
    char region[sizeof m->region_id];
    snprintf(region, sizeof region, "%s", m->region_id);
    core_clean_name(region);
    int w = snprintf(msg, cap, "%s%s%s%c", region, m->country[0] ? ", " : "", m->country, APP_PART_SEP), any = 0;
    for (int i = 0; i < 3 && w >= 0 && (size_t)w < cap; i++)
        if (has[i][0]) {
            w += snprintf(msg + w, cap - (size_t)w, "%s%s", any ? " " : "", has[i]);
            any = 1;
        }
    if (!any && w >= 0 && (size_t)w < cap) snprintf(msg + w, cap - (size_t)w, "%s", text(TXT_MAP_ROADS_ONLY));
}

void app_close_maps(void)
{
    /* the route's points, the tiles in the cache and the events' road segments come from
     * these maps */
    route_drop();
    traffic_off_roads();
    mm_cache_clear(&S.cache);
    S.pos_err = APP_E_NOMAP;
    for (int i = 0; i < S.n_maps; i++)
        munmap((void *)S.mem[i], S.mem_len[i]);
    S.n_maps = 0;
    S.frame_ok = 0;
}

int app_open_map(const char *path, char *msg, size_t cap)
{
    if (S.n_maps >= APP_MAX_MAPS) {
        char n[16];
        snprintf(n, sizeof n, "%d", APP_MAX_MAPS);
        text_put(msg, cap, TXT_MAP_TOO_MANY, n, NULL, NULL);
        return MM_E_LIMIT;
    }
    size_t len = 0;
    const uint8_t *mem = map_file(path, &len);
    if (!mem) {
        text_put(msg, cap, TXT_MAP_UNREADABLE, NULL, NULL, NULL);
        return MM_E_IO;
    }
    int i = S.n_maps;
    int e = open_mapped(&S.maps[i], mem, len);
    if (e == MM_OK && S.n_maps > 0 && S.maps[i].h.coord_bits != S.maps[0].h.coord_bits)
        e = MM_E_FORMAT;               /* all maps of one view must share the grid */
    if (e != MM_OK) {
        munmap((void *)mem, len);
        text_error(e, msg, cap);
        return e;
    }
    S.mem[i] = mem;
    S.mem_len[i] = len;
    S.mp[i] = &S.maps[i];
    snprintf(S.file[i], sizeof S.file[i], "%s", base_name(path));
    S.n_maps++;
    describe_map(&S.maps[i], msg, cap);
    return MM_OK;
}

int app_check_file(const char *path, char *msg, size_t cap)
{
    size_t len = 0;
    const uint8_t *mem = map_file(path, &len);
    if (!mem) {
        text_put(msg, cap, TXT_MAP_UNREADABLE, NULL, NULL, NULL);
        return MM_E_IO;
    }
    static mm_map m;                   /* 1.8 KiB: not on the stack */
    int e = open_mapped(&m, mem, len);
    if (e == MM_OK) e = mm_check_crc(&m);
    if (e == MM_OK && S.n_maps > 0 && m.h.coord_bits != S.maps[0].h.coord_bits) {
        munmap((void *)mem, len);
        char mine[8], theirs[8];
        snprintf(mine, sizeof mine, "%u", m.h.coord_bits);
        snprintf(theirs, sizeof theirs, "%u", S.maps[0].h.coord_bits);
        text_put(msg, cap, TXT_MAP_GRID, mine, theirs, NULL);
        return MM_E_FORMAT;
    }
    if (e == MM_OK) describe_map(&m, msg, cap);
    else text_error(e, msg, cap);
    munmap((void *)mem, len);
    return e;
}

/* Where to look first: the tile nearest to the centre of the map's data, each tile weighted
 * with its size (as in the emulator: the middle of the tile grid can be empty). */
int app_data_centre(double *lon, double *lat)
{
    if (!S.n_maps) return APP_E_NOMAP;
    const mm_map *m0 = &S.maps[0];
    const mm_header *h = &m0->h;
    double sx = 0, sy = 0, sw = 0, best = -1;
    int32_t bx = (int32_t)(h->tile_x0 + h->tiles_w / 2u), by = (int32_t)(h->tile_y0 + h->tiles_h / 2u);
    /* a grid too large to walk (the header's word, bounded only by the file's length): the
     * middle of the grid */
    int passes = (uint64_t)h->tiles_w * h->tiles_h <= APP_CENTRE_CELLS ? 2 : 0;
    for (int pass = 0; pass < passes; pass++)
        for (int32_t ty = (int32_t)h->tile_y0; ty < (int32_t)(h->tile_y0 + h->tiles_h); ty++)
            for (int32_t tx = (int32_t)h->tile_x0; tx < (int32_t)(h->tile_x0 + h->tiles_w); tx++) {
                uint32_t off, size;
                if (mm_tile_find(&S.maps[0], tx, ty, &off, &size) != MM_OK)
                    continue;
                if (pass == 0) {
                    sx += (double)size * tx;
                    sy += (double)size * ty;
                    sw += size;
                } else if (sw > 0) {
                    double dx = tx - sx / sw, dy = ty - sy / sw, d2 = dx * dx + dy * dy;
                    if (best < 0 || d2 < best) { best = d2; bx = tx; by = ty; }
                }
            }
    int sh = 32 - h->tile_level;
    mm_world_to_lonlat(((uint32_t)bx << sh) + (1u << (sh - 1)), ((uint32_t)by << sh) + (1u << (sh - 1)), lon, lat);
    return MM_OK;
}

/* ---------------------------------------------------------------- drawing */
/* Time spent in the display port (the app's recording of lines and labels), so that the
 * driver's part of a frame can be told apart, as in the emulator. */
static const app_sink *s_sink;
static double s_port_ms;

static void c_line(void *u, int16_t x0, int16_t y0, int16_t x1, int16_t y1, const mm_style *st)
{
    (void)u;
    double t = core_now_ms();
    s_sink->line(s_sink->user, x0, y0, x1, y1, st);
    s_port_ms += core_now_ms() - t;
}

static void c_text(void *u, const char *utf8, int16_t x, int16_t y, float angle, const mm_style *st)
{
    (void)u;
    double t = core_now_ms();
    s_sink->text(s_sink->user, utf8, x, y, angle, st);
    s_port_ms += core_now_ms() - t;
}

static int c_width(void *u, const char *utf8, const mm_style *st)
{
    (void)u;
    double t = core_now_ms();
    int w = s_sink->text_width(s_sink->user, utf8, st);
    s_port_ms += core_now_ms() - t;
    return w;
}


int app_render(const mm_view *v, uint8_t casing, uint8_t no_labels, const app_sink *sink)
{
    if (!S.n_maps) return APP_E_NOMAP;
    if (!sink || !sink->line || !core_is_pos(v->lon, v->lat) || !(v->zoom >= APP_ZOOM_MIN && v->zoom <= APP_ZOOM_MAX) ||
        v->width < 1 || v->height < 1)
        return MM_E_LIMIT;                     /* the test of the zoom is false for one that is no number, too */
    mm_draw d = {c_line, sink->text ? c_text : NULL, NULL, casing, 6, 12,
                 sink->text_width ? c_width : NULL, no_labels};
    s_sink = sink;
    s_port_ms = 0;
    double t0 = core_now_ms();
    S.render_err = mm_render(S.mp, S.n_maps, v, &d, &S.rmem, &S.st, S.cache.size ? &S.cache : NULL);
    S.render_ms = core_now_ms() - t0;
    S.port_ms = s_port_ms;
    if (S.route.n) {
        /* While the route is followed, only the part still ahead is drawn, as in the
         * emulator: from the point behind the last position on it (the vehicle is between
         * the points seg - 1 and seg). mm_route_draw reads only the points, their number and
         * coord_bits, so a later start is all it takes. */
        mm_route shown = S.route;
        const mm_nav_route *f = &S.follow;
        if (f->joined && f->pt == S.route.pt && f->n == S.route.n && f->seg > 1 && f->seg < S.route.n) {
            shown.pt += f->seg - 1;
            shown.n -= f->seg - 1;
        }
        mm_route_draw(&shown, v, &d);
    }
    traffic_draw(v, &d);
    S.view = *v;
    S.frame_ok = 1;
    return S.render_err;
}

/* ---------------------------------------------------------------- route */
void app_set_ends(int have_start, double lon0, double lat0, int from_fix, int have_goal, double lon1, double lat1)
{
    S.have_start = have_start && core_is_pos(lon0, lat0);
    S.from_fix = from_fix;
    S.have_goal = have_goal && core_is_pos(lon1, lat1);
    S.rs[0] = lon0;
    S.rs[1] = lat0;
    S.rs[2] = lon1;
    S.rs[3] = lat1;
    S.drove = 0;
    traffic_forget();
}

void app_route_clear(void)
{
    S.have_start = S.have_goal = S.from_fix = 0;
    traffic_unshow();
    route_drop();
}

/* asked by the driver again and again during a search: not 0 = give it up */
static int route_too_long(void *user)
{
    return core_now_ms() > *(const double *)user;
}

int app_route(void)
{
    double t0 = core_now_ms();
    double until = t0 + (S.route_max_ms > 0.0 ? S.route_max_ms : APP_ROUTE_MAX_MS);
    int e = MM_OK;
    mm_route_opts ro = S.ropt;
    ro.area_pct = S.jam_areas ? 0 : 1;        /* smaller roads around closures, or jams too */
    ro.yield = route_too_long;                /* MM_E_STOPPED: no route, the cache whole again */
    ro.yield_user = &until;
    mm_nav_pos from;
    S.have_prog = 0;
    if (!S.n_maps) e = APP_E_NOMAP;
    else if (!S.have_goal || (!S.from_fix && !S.have_start)) e = APP_E_NOENDS;
    else if (S.from_fix && !S.have_fix) e = APP_E_NOFIX;
    else if (S.from_fix) {
        /* A route from the GPS fix, as a device asks for it while driving: the fix is put on
         * its road with its course, and the search starts there in that direction. */
        e = mm_nav_snap(S.mp, S.n_maps, &S.fix, NULL, &S.cache, &from);
        ro.start = &from.road;
        S.rs[0] = S.fix.lon;
        S.rs[1] = S.fix.lat;
    }
    if (e == MM_OK)
        e = mm_route_find(S.mp, S.n_maps, S.rs[0], S.rs[1], S.rs[2], S.rs[3], &ro, &S.cache, &S.route);
    else
        mm_route_release(&S.route, &S.cache);
    S.route_ms = core_now_ms() - t0;
    S.route_err = e;
    S.route_tried = 1;
    if (e == MM_OK) {
        mm_nav_route_start(&S.follow, &S.route);
        S.route_gen++;                 /* announcements start again for this route */
        S.route_traffic_gen = S.traffic_gen;
    }
    traffic_show();                    /* the events on this route */
    return e;
}

void app_set_use_restricted(int on)
{
    S.ropt.use_restricted = on ? 1 : 0;
}

/* ---------------------------------------------------------------- GPS */
/* Following the route: the driver's defaults, except that a change of the road's name
 * without a turn is not a manoeuvre of its own. In towns names change often on a road that
 * goes straight on; the next manoeuvre is then the next real one ("in 1.7 km turn right"),
 * and the road's name is shown as the road the vehicle is on. */
static mm_nav_opts nav_opts(void)
{
    mm_nav_opts o;
    memset(&o, 0, sizeof o);
    o.skip = 1u << MM_NAV_NAME;
    return o;
}

void core_follow_route(const mm_nav_fix *f)
{
    mm_nav_opts o = nav_opts();
    S.have_prog = mm_nav_route_follow(&S.follow, &S.route, f, &o, &S.prog) == MM_OK;
}


int app_fix(const mm_nav_fix *fix)
{
    int out = 0;
    uint32_t seq = S.say_seq;
    if (!core_is_pos(fix->lon, fix->lat)) return 0;                /* no position: not a fix */
    mm_nav_fix fx = *fix;
    if (!isfinite(fx.speed)) fx.speed = -1.0f;                /* not known */
    if (!isfinite(fx.course)) fx.course = -1.0f;
    if (fx.course >= 360.0f) fx.course = fmodf(fx.course, 360.0f);
    if (fx.speed < 0.0f) fx.course = -1.0f;   /* a course without a speed: not trusted */
    const mm_nav_fix *f = &fx;
    S.fix = fx;
    S.have_fix = 1;
    S.pos_err = S.n_maps ? mm_nav_snap(S.mp, S.n_maps, f, NULL, &S.cache, &S.pos) : APP_E_NOMAP;
    S.have_prog = 0;
    if (S.route.n && S.route_err == MM_OK) {
        core_follow_route(f);
        /* the route was left: a new one from where the vehicle is now, in its direction */
        if (S.have_prog && (S.prog.flags & MM_NAV_OFF_ROUTE) && S.have_goal) {
            S.from_fix = 1;
            S.reroutes++;
            out |= APP_FIX_REROUTED;
            if (app_route() == MM_OK) core_follow_route(f);
        }
    } else if (S.from_fix && S.have_goal && S.route_err == APP_E_NOFIX) {
        /* the route was asked for before the first fix */
        out |= APP_FIX_ROUTED;
        if (app_route() == MM_OK) core_follow_route(f);
    }
    /* traffic first: it may search a new route, which the summary then is about */
    char traffic[200] = "";
    if (S.have_prog) traffic_step(f, &out, traffic, sizeof traffic);
    else S.offer = 0;
    if (S.have_prog) text_announce(out & APP_FIX_REROUTED);
    if (traffic[0]) text_say_add(seq, traffic);
    if (S.say_seq != seq) out |= APP_FIX_SAY;
    /* the goal reached after a drive to it: said above, and the route has done its work */
    if (S.have_prog && (S.prog.flags & MM_NAV_ON_ROUTE)) {
        if (!(S.prog.flags & MM_NAV_ARRIVED)) S.drove = 1;
        else if (S.drove) {
            out |= APP_FIX_ARRIVED;
            app_route_clear();
        }
    }
    return out;
}

void app_fix_clear(void)
{
    S.have_fix = 0;
    S.have_prog = 0;
    S.pos_err = APP_E_NOFIX;
}

void core_clean_name(char *s)
{
    for (; *s; s++)                    /* (0x1f: between name and reference number) */
        if ((unsigned char)*s < 0x20 || *s == 0x7f) *s = ' ';
}

void app_pos_name(char *out, size_t cap)
{
    out[0] = 0;
    if (!S.have_fix || S.pos_err || S.pos.road.name < 0 || cap < 2) return;
    if (mm_name(S.pos.road.map, (uint32_t)S.pos.road.name, out, cap) < 0) out[0] = 0;
    core_clean_name(out);
    if (out[0] == ' ') memmove(out, out + 1, strlen(out));
}

/* fast road: by the GPS speed, without one by the class of the road the vehicle is on */
int core_is_fast(void)
{
    if (S.fix.speed >= 0.0f) return S.fix.speed >= APP_FAST_MS;
    if (S.prog.road < S.route.n_road) {
        int c = S.route.road[S.prog.road].cls;
        return c == MM_MOTORWAY || c == MM_TRUNK || c == MM_MOTORWAY_LINK || c == MM_TRUNK_LINK;
    }
    return 0;
}

float app_heading(void)
{
    if (!S.have_fix) return -1.0f;
    if (S.fix.speed >= 0.0f && S.fix.speed < APP_SLOW_MS) return -1.0f;
    if (S.have_prog && (S.prog.flags & MM_NAV_ON_ROUTE)) return S.prog.bearing;
    if (!S.pos_err && (S.pos.flags & MM_NAV_COURSE)) return S.pos.bearing;
    return S.fix.course >= 0.0f ? S.fix.course : -1.0f;
}

int app_here(double *lon, double *lat)
{
    *lon = *lat = 0.0;
    if (!S.have_fix) return 0;
    if (S.have_prog && (S.prog.flags & MM_NAV_ON_ROUTE)) {
        *lon = S.prog.lon;
        *lat = S.prog.lat;
    } else if (!S.pos_err) {
        *lon = S.pos.lon;
        *lat = S.pos.lat;
    } else {
        *lon = S.fix.lon;
        *lat = S.fix.lat;
    }
    return 1;
}

int app_describe(double lon, double lat, char *out, size_t cap)
{
    out[0] = 0;
    if (!S.n_maps) return APP_E_NOMAP;
    if (!core_is_pos(lon, lat)) return MM_E_NOROAD;
    /* a fix without a course: the nearest road within the radius */
    mm_nav_fix fx = {lon, lat, -1.0f, -1.0f, 0};
    mm_nav_opts o;
    memset(&o, 0, sizeof o);
    o.radius_m = 100.0f;
    mm_nav_pos pos;
    int e = mm_nav_snap(S.mp, S.n_maps, &fx, &o, &S.cache, &pos);
    if (e != MM_OK) return e;
    for (int i = 0; i < S.n_maps; i++)
        if (pos.road.map == &S.maps[i]) text_road_label(i, pos.road.name, 0, out, cap);
    return MM_OK;
}
