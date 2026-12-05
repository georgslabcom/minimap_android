/*
 * App core: the search for start and goal. See app_core.h and app_internal.h.
 */
#include "app_internal.h"

#include <ctype.h>
#include <stdlib.h>

/* ---------------------------------------------------------------- search for start and goal */
static void file_to_world(const mm_map *m, int32_t x, int32_t y, uint32_t *wx, uint32_t *wy)
{
    int sh = 32 - m->h.coord_bits;
    *wx = (uint32_t)x << sh;
    *wy = (uint32_t)y << sh;
}

static int on_some_map(double lon, double lat)
{
    if (lon < -180 || lon > 180 || lat < -85 || lat > 85) return 0;
    uint32_t wx, wy;
    mm_lonlat_to_world(lon, lat, &wx, &wy);
    for (int i = 0; i < S.n_maps; i++) {
        const mm_header *h = &S.maps[i].h;
        uint32_t tx = wx >> (32 - h->tile_level), ty = wy >> (32 - h->tile_level);
        if (tx >= h->tile_x0 && tx < h->tile_x0 + h->tiles_w && ty >= h->tile_y0 && ty < h->tile_y0 + h->tiles_h)
            return 1;
    }
    return 0;
}

/* "53.55, 9.93" / "53.55 9.93" / "9.93;53.55": two numbers and nothing else */
static int parse_coords(const char *s, double *a, double *b)
{
    char *end;
    *a = strtod(s, &end);
    if (end == s) return 0;
    s = end;
    while (*s == ' ' || *s == ',' || *s == ';' || *s == '\t') s++;
    *b = strtod(s, &end);
    if (end == s) return 0;
    for (s = end; *s; s++)
        if (!isspace((unsigned char)*s)) return 0;
    return isfinite(*a) && isfinite(*b);       /* strtod also reads "nan" and "inf" */
}

static void trim(char *s)
{
    size_t n = strlen(s);
    while (n && isspace((unsigned char)s[n - 1])) s[--n] = 0;
    size_t k = 0;
    while (s[k] && isspace((unsigned char)s[k])) k++;
    if (k) memmove(s, s + k, n - k + 1);
}

static const text_id place_kind[3] = {TXT_PLACE_CITY, TXT_PLACE_TOWN, TXT_PLACE_VILLAGE};

/* "Lübeck (town)" */
static void place_text(const char *name, int type, char *out, size_t cap)
{
    text_id kind = type == MM_PLACE_CITY ? TXT_PLACE_CITY : type == MM_PLACE_TOWN ? TXT_PLACE_TOWN : TXT_PLACE_VILLAGE;
    text_put(out, cap, TXT_PLACE_WITH_KIND, name, text(kind), NULL);
}

/* "Street 12", "Street 12 a", "Street 12-14": the house number at the end, or NULL */
static char *split_number(char *s)
{
    char *sp = strrchr(s, ' ');
    if (!sp) return NULL;
    char *last = sp + 1;
    if (isdigit((unsigned char)last[0])) {
        *sp = 0;
        trim(s);
        return last;
    }
    /* a single letter after the number: "12 a" */
    if (last[0] && !last[1] && isalpha((unsigned char)last[0]) && sp > s) {
        char *sp2 = sp - 1;
        while (sp2 > s && *sp2 != ' ') sp2--;
        if (*sp2 == ' ' && isdigit((unsigned char)sp2[1])) {
            *sp2 = 0;
            trim(s);
            return sp2 + 1;
        }
    }
    return NULL;
}

/* "..., Town", "..., 12345 Town" or "..., 12345": cuts s at its last comma and gives the town
 * and the postcode behind it (NULL = none). Returns 1 if there was a comma. */
static int split_area(char *s, char **town, char **postcode)
{
    *town = *postcode = NULL;
    char *comma = strrchr(s, ',');
    if (!comma) return 0;
    *comma = 0;
    char *t = comma + 1;
    trim(s);
    trim(t);
    if (isdigit((unsigned char)t[0])) {
        *postcode = t;
        char *sp = strchr(t, ' ');
        if (sp) { *sp = 0; t = sp + 1; trim(t); }
        else t = NULL;
    }
    if (t && t[0]) *town = t;
    return 1;
}

/* "Lübeck (town)", as a match is shown: the name alone */
static void cut_place_type(char *s)
{
    size_t n = strlen(s);
    for (int i = 0; i < 3; i++) {
        char kind[64];                 /* what follows the name: " (town)" */
        size_t l = text_put(kind, sizeof kind, TXT_PLACE_WITH_KIND, "", text(place_kind[i]), NULL);
        if (n > l && !strcmp(s + n - l, kind)) { s[n - l] = 0; return; }
    }
}

/* The name table of a map is sorted by bytes (FORMAT.md 3.3), so the names that begin with a
 * prefix follow each other from the first name that is not smaller than it. */
static uint32_t first_not_below(mm_map *m, const char *prefix)
{
    uint32_t lo = 0, hi = m->h.n_names;
    char buf[MM_NAME_MAX];
    while (lo < hi) {
        uint32_t mid = lo + (hi - lo) / 2;
        if (mm_name(m, mid, buf, sizeof buf) < 0) buf[0] = 0;
        if (strcmp(buf, prefix) < 0) lo = mid + 1; else hi = mid;
    }
    return lo;
}

static int cmp_str(const void *a, const void *b) { return strcmp((const char *)a, (const char *)b); }

int app_suggest(const char *prefix, char out[][APP_SUGGEST_LEN], int max)
{
    static char all[64][APP_SUGGEST_LEN];
    size_t len = strlen(prefix);
    int n = 0;
    if (!len || max <= 0) return 0;
    for (int k = 0; k < S.n_maps; k++) {
        mm_map *m = &S.maps[k];
        char buf[MM_NAME_MAX];
        uint32_t i = first_not_below(m, prefix);
        /* a few hundred names at most: the same name comes once per reference number */
        for (int seen = 0; i < m->h.n_names && seen < 400 && n < 64; i++, seen++) {
            if (mm_name(m, i, buf, sizeof buf) < 0 || strncmp(buf, prefix, len)) break;
            char *ref = strchr(buf, 0x1f);
            if (ref) *ref = 0;                   /* the name without its reference number */
            int dup = 0;
            for (int j = 0; j < n && !dup; j++) dup = !strcmp(all[j], buf);
            if (!dup) snprintf(all[n++], APP_SUGGEST_LEN, "%s", buf);
        }
    }
    qsort(all, (size_t)n, sizeof all[0], cmp_str);
    if (n > max) n = max;
    memcpy(out, all, (size_t)n * sizeof all[0]);
    for (int i = 0; i < n; i++) core_clean_name(out[i]);    /* shown in a list */
    return n;
}

/* the city, town or village nearest to a point, within the tiles around it ("" = none) */
typedef struct {
    int32_t x, y;
    double best;
    int32_t name;
} near_ctx;

static void near_cb(void *user, const mm_place *p)
{
    near_ctx *c = (near_ctx *)user;
    double dx = (double)p->x - c->x, dy = (double)p->y - c->y, d = dx * dx + dy * dy;
    if (c->best < 0 || d < c->best) { c->best = d; c->name = (int32_t)p->name; }
}

static void town_of(mm_map *m, int32_t x, int32_t y, char *out, size_t cap)
{
    out[0] = 0;
    if (!mm_has_places(m)) return;
    near_ctx c = {x, y, -1, -1};
    int sh = m->h.coord_bits - m->h.tile_level;
    for (int dy = -1; dy <= 1; dy++)
        for (int dx = -1; dx <= 1; dx++)
            mm_places_in_tile(m, (x >> sh) + dx, (y >> sh) + dy, near_cb, &c);
    if (c.name >= 0 && mm_name(m, (uint32_t)c.name, out, cap) < 0) out[0] = 0;
    core_clean_name(out);
}

/* House numbers of one street name that lie together: an occurrence of the street. A number
 * joins the first group of its map, label and postcode whose first number is within
 * GROUP_M; a number without a postcode joins any such group, and a group without one takes
 * the postcode of the first number that has one. The group's place is the number nearest
 * to the middle of its numbers so far. The search reports numbers in file order, so when
 * the table is full a new group takes the place of the group furthest from the reference
 * point, if it is nearer: the groups kept are the nearest ones. */
#define GROUP_M 3000.0
#define MAX_GROUPS 512
#define MAX_NUMBERS 100000             /* house numbers of one search: more are not looked at. The
                                        * driver reports each of a street, and a damaged map can
                                        * make that many more than any street has */

typedef struct {
    int map;
    uint32_t name;
    uint16_t postcode;
    int32_t x0, y0;                    /* its first number */
    double sx, sy;                     /* sum of the positions */
    int n;
    int32_t x, y;                      /* the chosen number */
    char number[MM_ADDR_TEXT];
    double d0;                         /* first number to the reference point, squared */
} group;

static struct {
    group g[MAX_GROUPS];
    int ng;
    int numbers;                       /* reported in this search */
    int map;
    double r2;                         /* GROUP_M squared, in file units */
    int32_t rx, ry;                    /* the reference point, file units */
    uint16_t no_pc;                    /* postcode index of "no postcode" in this map, or 0xFFFF */
} G;

static void group_cb(void *user, const mm_address *a)
{
    (void)user;
    if (G.numbers >= MAX_NUMBERS) return;
    G.numbers++;
    int k;
    for (k = 0; k < G.ng; k++) {
        group *g = &G.g[k];
        double dx = (double)a->x - g->x0, dy = (double)a->y - g->y0;
        int pc = g->postcode == a->postcode || a->postcode == G.no_pc || g->postcode == G.no_pc;
        if (g->map == G.map && g->name == a->name && pc && dx * dx + dy * dy <= G.r2) break;
    }
    double rx = (double)a->x - G.rx, ry = (double)a->y - G.ry, d0 = rx * rx + ry * ry;
    if (k == G.ng) {
        if (G.ng < MAX_GROUPS) G.ng++;
        else {
            int far = 0;
            for (int j = 1; j < G.ng; j++)
                if (G.g[j].d0 > G.g[far].d0) far = j;
            if (G.g[far].d0 <= d0) return;     /* further than every group kept */
            k = far;
        }
        group *g = &G.g[k];
        memset(g, 0, sizeof *g);
        g->map = G.map;
        g->name = a->name;
        g->postcode = a->postcode;
        g->x0 = a->x;
        g->y0 = a->y;
        g->d0 = d0;
    }
    group *g = &G.g[k];
    if (g->postcode == G.no_pc) g->postcode = a->postcode;
    g->sx += a->x;
    g->sy += a->y;
    g->n++;
    /* the number nearest to the middle so far */
    double mx = g->sx / g->n, my = g->sy / g->n;
    double dn = (a->x - mx) * (a->x - mx) + (a->y - my) * (a->y - my);
    double dc = (g->x - mx) * (g->x - mx) + (g->y - my) * (g->y - my);
    if (g->n == 1 || dn < dc) {
        g->x = a->x;
        g->y = a->y;
        snprintf(g->number, MM_ADDR_TEXT, "%s", a->number);
    }
}

static int cmp_match(const void *a, const void *b)
{
    float da = ((const app_match *)a)->dist_m, db = ((const app_match *)b)->dist_m;
    return da < db ? -1 : da > db;
}


int app_matches(const char *query, double ref_lon, double ref_lat, app_match *out, int max)
{
    static app_match all[MAX_GROUPS + 64];
    int n = 0;
    char q[256];
    snprintf(q, sizeof q, "%s", query);
    trim(q);
    if (!q[0] || !S.n_maps || !core_is_pos(ref_lon, ref_lat)) return 0;

    /* a position: "lat, lon" as most map apps write it; "lon, lat" if only that lies on a map */
    double a, b;
    if (parse_coords(q, &a, &b)) {
        int swap = !on_some_map(b, a) && on_some_map(a, b);
        double lon = swap ? a : b, lat = swap ? b : a;
        if (lat < -85 || lat > 85 || lon < -180 || lon > 180) return 0;
        if (max > 0) {
            out->lon = lon;
            out->lat = lat;
            out->dist_m = core_metres(ref_lon, ref_lat, lon, lat);
            snprintf(out->what, sizeof out->what, "%.5f, %.5f", lat, lon);
            out->area[0] = 0;
        }
        return 1;
    }

    /* a match as it is shown, typed or edited: "Street 12, 23552 Lübeck" (the postcode and
     * the town must then be the match's), "Lübeck (town)" */
    char *in_town, *in_pc;
    int comma = split_area(q, &in_town, &in_pc);
    if (!comma) cut_place_type(q);
    if (!q[0]) return 0;

    /* places with exactly this name (a place has no area behind a comma) */
    for (int k = 0; k < S.n_maps && n < 64 && !comma; k++) {
        if (!mm_has_places(&S.maps[k])) continue;
        mm_place pl[32];
        int c = mm_find_places(&S.maps[k], q, pl, 32);
        for (int i = 0; i < c && i < 32 && n < 64; i++) {
            app_match *m = &all[n++];
            uint32_t wx, wy;
            file_to_world(&S.maps[k], pl[i].x, pl[i].y, &wx, &wy);
            mm_world_to_lonlat(wx, wy, &m->lon, &m->lat);
            char name[121];
            snprintf(name, sizeof name, "%.120s", q);
            place_text(name, pl[i].type, m->what, sizeof m->what);
            m->area[0] = 0;
        }
    }

    /* the street, with or without a house number */
    char street[256];
    snprintf(street, sizeof street, "%s", q);
    char *number = split_number(street);
    G.ng = 0;
    G.numbers = 0;
    for (int k = 0; k < S.n_maps; k++) {
        mm_map *m = &S.maps[k];
        if (!mm_has_addresses(m)) continue;
        double u = core_unit_m(m->h.coord_bits, ref_lat);
        G.r2 = (GROUP_M / u) * (GROUP_M / u);
        G.map = k;
        uint32_t wx, wy;
        mm_lonlat_to_world(ref_lon, ref_lat, &wx, &wy);
        G.rx = (int32_t)(wx >> (32 - m->h.coord_bits));
        G.ry = (int32_t)(wy >> (32 - m->h.coord_bits));
        char pc0[8];
        G.no_pc = mm_postcode(m, 0, pc0, sizeof pc0) >= 0 && !pc0[0] ? 0 : 0xFFFF;
        mm_search_address(m, &S.cache, street, number, in_pc, group_cb, NULL);
    }
    for (int k = 0; k < G.ng && n < MAX_GROUPS + 64; k++) {
        group *g = &G.g[k];
        mm_map *m = &S.maps[g->map];
        app_match *r = &all[n];
        char name[MM_NAME_MAX], town[MM_NAME_MAX], pc[16] = "";
        if (mm_name(m, g->name, name, sizeof name) < 0) name[0] = 0;
        char *ref = strchr(name, 0x1f);
        if (ref) *ref = 0;
        mm_postcode(m, g->postcode, pc, sizeof pc);
        town_of(m, g->x, g->y, town, sizeof town);
        town[60] = 0;                  /* as much of it as is shown */
        if (in_town && strcmp(in_town, town)) continue;
        snprintf(r->what, sizeof r->what, "%.120s%s%s", name, number ? " " : "", number ? g->number : "");
        snprintf(r->area, sizeof r->area, "%s%s%.60s", pc, pc[0] && town[0] ? " " : "", town);
        uint32_t wx, wy;
        file_to_world(m, g->x, g->y, &wx, &wy);
        mm_world_to_lonlat(wx, wy, &r->lon, &r->lat);
        /* the same street, postcode and town once (a long street, or two map files) */
        int dup = 0;
        for (int j = 0; j < n && !dup; j++)
            dup = !strcmp(all[j].what, r->what) && !strcmp(all[j].area, r->area);
        if (!dup) n++;
    }
    for (int i = 0; i < n; i++) {
        all[i].dist_m = core_metres(ref_lon, ref_lat, all[i].lon, all[i].lat);
        core_clean_name(all[i].what);          /* names of the map: shown, and parts of one answer */
        core_clean_name(all[i].area);
    }
    qsort(all, (size_t)n, sizeof all[0], cmp_match);
    memcpy(out, all, (size_t)(n < max ? n : max) * sizeof all[0]);
    return n;
}
