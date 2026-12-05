/*
 * What the files of the app core share among themselves. Not for the users of the core:
 * those have app_core.h.
 *
 *   app_core.c      the state, the cache, the maps, drawing, the route, GPS fixes
 *   app_text.c      the words: every text (app_texts.h), turn directions, announcements
 *   app_search.c    the search for start and goal
 *   app_traffic.c   traffic events: on the roads, on the map, while driving
 *   app_stats.c     the statistics lines
 *
 * A function that another file calls has its file's name in front (core_, text_, traffic_);
 * everything else is static in its file. One state, one thread: see app_core.h.
 */
#ifndef APP_INTERNAL_H
#define APP_INTERNAL_H

#include "app_core.h"
#include "app_texts.h"

#include <math.h>
#include <stdio.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

/* the one state of the core (app_core.c); app_get() gives it to the users, read-only */
extern app_state S;

/* ---------------------------------------------------------------- app_core.c */
/* metres per unit of a grid of 2^bits units around the world, at a latitude: file units with
 * a map's coord_bits, world units with 32 */
double core_unit_m(int bits, double lat);
/* a position from outside is one: a longitude, and a latitude up to APP_LAT_MAX */
int core_is_pos(double lon, double lat);
double core_now_ms(void);
float core_metres(double lon0, double lat0, double lon1, double lat1);
/* A text of a map file (a name, the region) for showing: every control byte as a blank, the
 * mark between a road's name and its reference number among them. The file says what it
 * likes; a line break or APP_PART_SEP from it must not reach a list or an answer. */
void core_clean_name(char *s);
/* the fix on the present route (app_state.prog) */
void core_follow_route(const mm_nav_fix *f);
/* fast road: by the GPS speed, without one by the class of the road the vehicle is on */
int core_is_fast(void);

/* ---------------------------------------------------------------- app_text.c */
/* the texts of app_texts.h by their ids: TXT_ERR_OK, ... */
typedef enum {
#define T(id, english) TXT_##id,
    APP_TEXTS(T)
#undef T
    TXT_COUNT
} text_id;

/* a text as it is: for one without places */
const char *text(text_id id);
/* A text with a, b and c in its places {0}, {1} and {2} (NULL: nothing there), into out:
 * always ends with 0, cut at cap. Returns its length. Only text goes in, so that no text of
 * any language can ask for more, or for something else, than it is given. out must not be
 * one of a, b, c. */
size_t text_put(char *out, size_t cap, text_id id, const char *a, const char *b, const char *c);
/* "error -2: not a minimap file or corrupt" */
void text_error(int e, char *out, size_t cap);
/* a road's name for the screen ("Holstenstraße (B 4)") or for speech ("Holstenstraße",
 * else "B 4"); "" if it has none. map: index in the maps given to the route search. */
void text_road_label(int map, int32_t name, int speech, char *out, size_t cap);
/* "300 m" / "1.2 km" on the screen, "300 metres" / "1.2 kilometres" in speech */
void text_dist(float d, int speech, char *out, size_t cap);
/* "less than a minute", "5 minutes" */
void text_minutes(float s, char *out, size_t cap);
/* after a fix on the route: what is to be said now, into app_state.say */
void text_announce(int rerouted);
/* one more sentence: after what was said since seq0 in this fix, or on its own */
void text_say_add(uint32_t seq0, const char *text);

/* ---------------------------------------------------------------- app_traffic.c */
void traffic_forget(void);             /* new ends: nothing declined, said or moved away from */
void traffic_unshow(void);             /* the route is cleared: no event it was moved away from is shown */
void traffic_show(void);               /* which events the map shows, for the present route */
void traffic_off_roads(void);          /* the maps are closed: no event on their roads */
/* after the fix was put on the route: look ahead, offer or search a new route; the text to
 * say goes to 'say' */
void traffic_step(const mm_nav_fix *f, int *out, char *say, size_t cap);
void traffic_draw(const mm_view *v, const mm_draw *d);

#endif
