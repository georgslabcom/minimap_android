/*
 * App core: the minimap driver used the way a device uses it, without anything of Android.
 * One state, one thread: every function here must be called from the same thread (the
 * driver thread of the app), because the driver has no locking. The JNI glue
 * (jni_bridge.c) and the host test (tests/host) are its two users.
 * Numbers from outside are checked here, not by the callers: a position that is not a
 * longitude and a latitude of the map's world (APP_LAT_MAX) is no position (no fix, no end
 * of a route, no line of a traffic event, no view).
 *
 *  - map files are memory-mapped and opened with mm_open (io.base), like flash on a device
 *  - one tile cache holds the tiles, the route search's work memory and the route
 *  - GPS fixes are put on the road (mm_nav_snap) and followed on the route
 *    (mm_nav_route_follow); a route that was left is searched again from the fix
 */
#ifndef APP_CORE_H
#define APP_CORE_H

#include <stddef.h>
#include <stdint.h>

#include "minimap.h"
#include "minimap_route.h"
#include "minimap_nav.h"

#define APP_MAX_MAPS 16
#define APP_MAX_CACHE_KB 4096
#define APP_STAT_LINES 6
#define APP_STAT_LEN 160

/* errors of the app on top of mm_err */
#define APP_E_NOMAP (-100)     /* no map is open */
#define APP_E_NOFIX (-101)     /* the route starts at the GPS position, and there is no fix yet */
#define APP_E_NOENDS (-102)    /* start or goal missing */

/* Between the parts of an answer that is one text (a map's region and what it holds; a match
 * and its area). No text has it inside: the core's own texts do not, and of what a map
 * file says (names, the region) every byte below 0x20 is shown as a blank. */
#define APP_PART_SEP 0x1f

/* a latitude beyond this is no position for the core (the map's projection ends at 85.0511) */
#define APP_LAT_MAX 85.06

/* app_fix() result bits */
#define APP_FIX_REROUTED 1     /* the route was left: a new route was searched from the fix */
#define APP_FIX_ROUTED 2       /* the first fix arrived and the route from it was searched */
#define APP_FIX_SAY 4          /* a new announcement is in app_state.say */
#define APP_FIX_ARRIVED 8      /* the goal was reached by driving there: the route is cleared */

/* Announcements of the next manoeuvre: on a fast road (GPS speed from 60 km/h, or without a
 * speed a motorway or trunk road or their ramps) at FAR_FAST and NEAR_FAST metres before it,
 * else at FAR_TOWN and NEAR_TOWN. A change of the road's name only at the near distance. */
#define APP_FAST_MS (60.0f / 3.6f)
#define APP_FAR_FAST 1000.0f
#define APP_NEAR_FAST 300.0f
#define APP_FAR_TOWN 200.0f
#define APP_NEAR_TOWN 50.0f

/* below this GPS speed the direction of travel is not trusted (app_heading) */
#define APP_SLOW_MS 3.0f

typedef struct {
    /* maps */
    int n_maps;
    mm_map maps[APP_MAX_MAPS];
    mm_map *mp[APP_MAX_MAPS];
    const uint8_t *mem[APP_MAX_MAPS];
    size_t mem_len[APP_MAX_MAPS];
    char file[APP_MAX_MAPS][64];       /* file name without directory */

    /* the one RAM budget of drawing and routing */
    uint8_t *cache_buf;
    uint32_t cache_kb;
    mm_cache cache;
    mm_render_mem rmem;
    mm_route_opts ropt;

    /* route */
    int have_start, have_goal;
    int from_fix;                      /* the route starts at the GPS fix */
    double rs[4];                      /* lon0 lat0 lon1 lat1 */
    mm_route route;
    int route_err, route_tried;
    double route_ms;
    double route_max_ms;               /* 0 = APP_ROUTE_MAX_MS; another time is the host test's */

    /* GPS */
    int have_fix;
    mm_nav_fix fix;
    int pos_err;
    mm_nav_pos pos;
    mm_nav_route follow;
    int have_prog;
    mm_nav_progress prog;
    int reroutes;

    /* announcements: what to say, a number that grows with every new one, and what has
     * been said about the present manoeuvre of the present route. In 'say', what comes from
     * the map (a road's name or number) stands between the bytes APP_SAY_NAME and
     * APP_SAY_NAME_END: the words around it are English, the map's are in its language, and
     * the voice can change for them. The two bytes are not part of the text. */
    char say[320];
    /* the country of the map those texts of 'say' come from, as the map file gives it: two
     * capital letters after ISO 3166-1 ("DE"), "" = the file does not say. The language its
     * names are spoken in follows from it. */
    char say_country[3];
    uint32_t say_seq;
    uint32_t route_gen;                /* grows with every route found */
    uint32_t ann_gen;                  /* the route the announcements below belong to */
    uint8_t ann_type, ann_exit, ann_far, ann_near, ann_arrived;
    uint32_t ann_index;
    /* a fix was on a route to the present goal with more than the arrival distance left:
     * the goal is driven to, and reaching it ends the route (app_fix) */
    uint8_t drove;

    /* last frame */
    int frame_ok;
    mm_view view;
    mm_render_stats st;
    int render_err;
    double render_ms, port_ms;         /* the render call, and the recording of its lines and labels in it */

    /* traffic events (their points and road segments are in app_traffic.c) */
    int n_traffic;
    uint32_t traffic_pts;
    uint32_t traffic_lines;            /* lines drawn of them in the last frame */
    int n_tev, n_tedge;                /* events found on the roads, and their segments */
    int n_unmatched;                   /* not found on the roads */
    int n_far;                         /* further than APP_TRAFFIC_NEAR_M from the route */
    int n_over;                        /* left out: beyond APP_TRAFFIC_TOTAL_M of lines */
    float traffic_m;                   /* length of the lines that were looked for on the roads */
    int n_shown;                       /* drawn: on the route, or a route was moved away from them */
    int jam_areas;                     /* smaller roads around jams too, not only closures */
    uint32_t traffic_gen;              /* grows when the events on the roads change */
    uint32_t route_traffic_gen;        /* the events the route was searched with */
    uint32_t handled_gen;              /* the events a new route was already searched for */
    int have_ahead;
    mm_nav_ahead ahead;                /* closed and slow roads on the route ahead */
    int offer;                         /* a new route is offered: searched at offer_until_ms */
    uint8_t offer_closed;              /*   for a closure (else for jams) */
    uint64_t offer_until_ms;           /*   fix time */
    int traffic_reroutes;
    int traffic_auto;                  /* searches again before the drive (app_traffic_check_route) */
} app_state;

/* the display port of the app: what the driver draws goes here */
typedef struct {
    void (*line)(void *user, int16_t x0, int16_t y0, int16_t x1, int16_t y1, const mm_style *st);
    void (*text)(void *user, const char *utf8, int16_t x, int16_t y, float angle, const mm_style *st);
    int (*text_width)(void *user, const char *utf8, const mm_style *st);   /* may be NULL */
    void *user;
} app_sink;

const app_state *app_get(void);

/* cache buffer of cache_kb KiB (64 .. APP_MAX_CACHE_KB). Called again: a new size; the
 * route is given up (its ends stay, and no traffic is shown without it). Returns 0 or -1
 * (no memory). */
int app_init(uint32_t cache_kb);

/* maps: close all, open one more (memory-mapped), check a file without keeping it open
 * (header and checksum). A file that is shorter than its header says is no map (MM_E_FORMAT):
 * it is never read beyond its end.
 * Closing gives up the route and takes the traffic events off the roads (their segments are
 * those of the closed maps): they stay stored and are to be given again (app_traffic_set). */
void app_close_maps(void);
int app_open_map(const char *path, char *msg, size_t cap);
int app_check_file(const char *path, char *msg, size_t cap);
/* where the first map has its data (the view to start with): the tile nearest to the centre
 * of its data; of a grid with more than APP_CENTRE_CELLS cells the middle, without a walk
 * over it (Germany as one map has 66,000 cells) */
#define APP_CENTRE_CELLS (1u << 22)
int app_data_centre(double *lon, double *lat);

/* draw the maps and the route; casing and no_labels as in mm_draw. MM_E_LIMIT for a view that
 * is none (a centre that is not a number, a zoom outside APP_ZOOM_MIN .. APP_ZOOM_MAX, no size)
 * or a sink without a line function. */
/* in app_state.say: before and after a text of the map (see there) */
#define APP_SAY_NAME 2
#define APP_SAY_NAME_END 3

#define APP_ZOOM_MIN 0.0f              /* the whole world on one tile of 256 pixels */
#define APP_ZOOM_MAX 24.0f             /* one pixel is one unit of the driver's world coordinates */
int app_render(const mm_view *v, uint8_t casing, uint8_t no_labels, const app_sink *sink);

/* route ends: start (or the GPS fix with from_fix) and goal */
void app_set_ends(int have_start, double lon0, double lat0, int from_fix, int have_goal, double lon1, double lat1);
/* A search that takes longer than this is given up (MM_E_STOPPED, no route): the driver's
 * one thread draws no map and takes no position while it searches. Searches over all of
 * Germany take well under a second on a PC. */
#define APP_ROUTE_MAX_MS 60000.0
int app_route(void);
void app_route_clear(void);

/* ---- search for start and goal: exactly as typed, no correction of the text ----
 * Suggestions: the names on the maps (streets, places) that begin with 'prefix', sorted,
 * each once. Returns how many were written. */
#define APP_SUGGEST_LEN 128
int app_suggest(const char *prefix, char out[][APP_SUGGEST_LEN], int max);

/* Matches: every place named exactly 'query', and every occurrence of the street 'query'
 * ("Street" or "Street 12"): its house numbers that lie together are one match, with the
 * postcode and the nearest city, town or village. Sorted by distance from ref_lon/ref_lat.
 * A match is found again by its own text, as shown or edited: "what, area" ("Bahnhofstraße 7,
 * 23552 Lübeck"; also with the postcode or the town alone; only the street's occurrences with
 * that postcode and that town), and a place with its type ("Lübeck (town)").
 * Two numbers and nothing else are a position, one match: "lat, lon" ("53.55, 9.93"; also
 * with a blank or a semicolon between them), or "lon, lat" if only that lies on a map.
 * Returns how many matches there are (up to max are written). */
typedef struct {
    double lon, lat;
    float dist_m;                      /* from the reference point */
    char what[160];                    /* "Bahnhofstraße 5", "Lübeck (town)" */
    char area[96];                     /* "23552 Lübeck"; "" for a place */
} app_match;
int app_matches(const char *query, double ref_lon, double ref_lat, app_match *out, int max);

/* One GPS fix: on the road, on the route, new route if the route was left. A course
 * without a speed is not used: receivers report one while standing still, and the fix
 * would not fit the road or the route it is on. A fix without a position (not a number) is
 * left out: 0, nothing changes.
 * The goal reached (the driver's MM_NAV_ARRIVED) after a fix further back on a route to it:
 * the arrival is announced and the route cleared as by app_route_clear(), with
 * APP_FIX_ARRIVED. A route whose goal is where the vehicle stands already is not driven:
 * it stays, shown as arrived. */
int app_fix(const mm_nav_fix *fix);
void app_fix_clear(void);

/* name of the road of the last fix ("" = none) */
void app_pos_name(char *out, size_t cap);

/* the name of the road nearest to a point within 100 m, for a point picked on the map
 * ("Holstenstraße (B 4)"); "" and an error (MM_E_NOROAD) if there is none */
int app_describe(double lon, double lat, char *out, size_t cap);

/* The direction of travel to turn the map to (heading up), degrees clockwise from north:
 * the route's direction while on the route, else the road's when the fix's course fits it,
 * else the GPS course. -1 = not known, or too slow to trust: keep the last one. */
float app_heading(void);

/* Where the vehicle is shown, and what the view follows: its place on the route while it is
 * on the route, else on its road, else the GPS fix itself. Returns 0 without a fix (lon and
 * lat are then 0). */
int app_here(double *lon, double *lat);

/* roads without through traffic: 0 = only near start and goal (default), 1 = like any other */
void app_set_use_restricted(int on);

/* The next manoeuvre for the screen, while a route is followed: its instruction in English
 * ("Turn right onto Reeperbahn"), the distance to it ("300 m") and the road the vehicle is
 * on. All "" if there is none. */
void app_nav_text(char *instr, size_t icap, char *dist, size_t dcap, char *road, size_t rcap);

/* ---- traffic: closures and jams from an online service ----
 * The service and its format are Kotlin's (app/src/main/java/minimap/android/traffic): here
 * the events arrive provider-neutral, as lines of lon/lat in the direction they affect. They
 * are drawn over the map (style classes below) and put on the roads for the route search
 * and the look ahead (mm_nav_match_line, mm_route_opts.event, mm_nav_route_ahead). */
#define APP_TRAFFIC_EVENTS 512
#define APP_TRAFFIC_POINTS 16384
#define APP_TRAFFIC_EDGES 4096         /* road segments of all events (24 bytes each) */
#define APP_CLASS_CLOSED 24            /* mm_style.cls of a drawn closure */
#define APP_CLASS_JAM 25               /* and of a jam */
#define APP_MATCH_PART 0.6f            /* an event is used if this part of its line lies on roads */
#define APP_TRAFFIC_NEAR_M 20000.0f    /* only events this close to the route are put on the roads */
#define APP_TRAFFIC_TOTAL_M 1000000.0f /* and of those, lines of this length together: the work
                                        * follows their length, whether a line finds roads or
                                        * not (about 3 ms per km on a PC), and the lines come
                                        * from a service. Real traffic stays far below */
#define APP_JAM_REROUTE_S 600.0f       /* a new route is offered when jams ahead add more than this */
#define APP_REROUTE_WAIT_MS 10000      /* the offer stands this long (cancel), then the search runs */
#define APP_TRAFFIC_AUTO 3             /* searches for traffic before the drive, per route asked for */
#define APP_TRAFFIC_SHOW 64            /* events a route was moved away from, still shown (the oldest goes) */

/* One closure or jam, as a service reports it. */
typedef struct {
    const double *line;                /* lon, lat per point, in the direction of travel it affects */
    int32_t n_pts;                     /* points of the line; an event with fewer than 2 is left out */
    int32_t delay_s;                   /* a jam: seconds lost against free flow, 0 = not known */
    float length_m;                    /*   over this many metres, 0 = not known */
    uint8_t closed;                    /* the road is closed; else it is slow (a jam) */
} app_event;

/* Replace all events by the n of ev (the lines are copied: they need not stay).
 * All are stored. Those within APP_TRAFFIC_NEAR_M of the present route are put on the roads
 * (mm_nav_match_line; the line reversed if that fits better) for the route search and the
 * look ahead: far ones would only cost time and room. Without a route none are. So the
 * events are to be given again when the route changes. Events that do not fit are left out,
 * the last first, and so are lines with a position that is not a number. A line that is
 * longer than what is left of APP_TRAFFIC_TOTAL_M is stored but not put on the roads
 * (app_state.n_over counts them). Returns how many are stored.
 * The map shows only some of them: those on the route (one of their road segments driven
 * in its direction), and those a route was moved away from (a new route for traffic, while
 * driving or before), until new ends are set or the route is cleared. Without a route
 * none; a new route shows those on it at once (app_route). */
int app_traffic_set(const app_event *ev, int n);

/* What happens with traffic while a route is followed (in app_fix):
 *  - every closure and every jam on the route ahead is announced once
 *  - when the events changed since the route was searched, and a closure lies ahead or the
 *    jams ahead add more than APP_JAM_REROUTE_S, a new route is offered (app_state.offer;
 *    announced) and searched APP_REROUTE_WAIT_MS later, unless app_traffic_cancel()
 *  - a search that comes back through the same event says "No faster way round", and that
 *    event is not offered again; nor is a cancelled one (until new ends are set) */
void app_traffic_cancel(void);

/* After app_traffic_set: traffic is asked for along a route, so the first route of a drive
 * is searched without it. A route that is not driven yet (no fix on it so far) and was
 * searched without these events is searched again at once, with the same ends, if one of
 * them lies on it: no offer, nothing has started. At most APP_TRAFFIC_AUTO times per route
 * asked for (app_set_ends). Returns 1 if the route was searched again. */
int app_traffic_check_route(void);

/* smaller roads around jams too (mm_route_opts.area_pct 50), or only around closures (1, the
 * default: as recommended by the driver, the areas cost much memory for little gain) */
void app_set_jam_areas(int on);

/* driving time left with today's traffic: the route's time left without the delays it was
 * searched with, plus the delay of the jams ahead now; -1 = not on a route */
float app_left_s(void);

/* The grid cells (cell_lon x cell_lat degrees; cell x = floor((lon + 180) / cell_lon),
 * y = floor((lat + 90) / cell_lat)) that the route ahead passes within margin_m, for
 * ahead_m along it from the vehicle (from the route's start before the first fix on it).
 * In the order the route reaches them, each once: x, y pairs into out. Returns how many
 * (up to max); 0 without a route, and for cells smaller than 0.001 degrees or numbers that
 * are none. The margin is 100 km at most. Traffic is asked for by these cells, so that a new
 * route over the same roads needs no new request. */
int app_traffic_cells(double cell_lon, double cell_lat, float ahead_m, float margin_m, int32_t *out, int max);

/* the statistics lines, like the bar of the emulator (c/examples/sdl_demo.c) */
void app_stats(char lines[APP_STAT_LINES][APP_STAT_LEN]);

/* text of an error code */
const char *app_err_text(int e);

#endif
