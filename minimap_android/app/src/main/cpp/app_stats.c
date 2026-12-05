/*
 * App core: the statistics lines. See app_core.h and app_internal.h.
 *
 * One short line for each area, with the figures that say how the driver is doing: memory,
 * times, and where the drive stands. A line should fit the width of a phone; what the screen
 * shows anyway (the manoeuvre, the position, the settings) is not repeated here.
 */
#include "app_internal.h"

/* ---------------------------------------------------------------- statistics */
void app_stats(char L[APP_STAT_LINES][APP_STAT_LEN])
{
    /* 1: memory. The driver's static state (sizes of this build, 64-bit on most phones), and
     * the cache buffer: what is free of it, and how many tiles it holds. */
    uint32_t ram_fixed = (uint32_t)(S.n_maps * sizeof(mm_map)) + (uint32_t)sizeof(mm_render_mem) +
                         (uint32_t)sizeof(mm_cache) + mm_route_static_size() + (uint32_t)sizeof(mm_nav_route);
    snprintf(L[0], APP_STAT_LEN, "RAM %.1f KiB fixed | cache %u KiB: %.0f free, %u tiles", ram_fixed / 1024.0,
             (unsigned)S.cache_kb, mm_cache_free(&S.cache) / 1024.0, S.cache.n);

    /* 2: the last frame: the time of the render call and the driver's part of it (the rest
     * is recording the lines and labels), the tiles it needed and those it had to decode */
    if (S.frame_ok)
        snprintf(L[1], APP_STAT_LEN, "frame z%.1f: %.1f ms (driver %.1f) | %u tile%s, %u decoded%s%s", S.view.zoom,
                 S.render_ms, S.render_ms - S.port_ms, S.st.tiles, S.st.tiles == 1 ? "" : "s", S.st.decodes,
                 S.st.cache == MM_FRAME_CACHE_TOO_SMALL ? " | CACHE TOO SMALL" : "",
                 S.render_err ? " | RENDER ERROR" : "");
    else
        snprintf(L[1], APP_STAT_LEN, "frame: %s", S.n_maps ? "none yet" : "no map loaded");

    /* 3: the route and its search */
    const mm_route *r = &S.route;
    if (S.route_tried && S.route_err == MM_OK && r->n)
        snprintf(L[2], APP_STAT_LEN, "route %.1f km, %.0f min | search %.0f ms, %u KiB, %u attempt%s",
                 r->length_m / 1000.0, r->time_s / 60.0, S.route_ms, r->work_bytes / 1024, r->attempts,
                 r->attempts == 1 ? "" : "s");
    else if (S.route_tried)
        snprintf(L[2], APP_STAT_LEN, "route error %d (%s), %.0f ms", S.route_err,
                 S.route_err == MM_E_LIMIT ? (r->missing_bytes ? "cache too small for the route" :
                                              "cache too small for the search") :
                 app_err_text(S.route_err), S.route_ms);
    else
        snprintf(L[2], APP_STAT_LEN, "route: none");

    /* 4: the GPS fix on its road */
    if (!S.have_fix)
        snprintf(L[3], APP_STAT_LEN, "GPS: no fix");
    else if (S.pos_err)
        snprintf(L[3], APP_STAT_LEN, "GPS: %s", S.pos_err == MM_E_NOROAD ? "no road within 50 m" :
                 app_err_text(S.pos_err));
    else {
        char name[MM_NAME_MAX], speed[24] = "";
        app_pos_name(name, sizeof name);
        if (S.fix.speed >= 0.0f) snprintf(speed, sizeof speed, " | %.0f km/h", S.fix.speed * 3.6);
        snprintf(L[3], APP_STAT_LEN, "GPS: %.40s (%s), %.0f m away%s", name[0] ? name : "road without a name",
                 mm_class_name(S.pos.road.cls), S.pos.dist_m, speed);
    }

    /* 5: following the route */
    if (S.have_prog) {
        char where[40];
        const mm_nav_progress *p = &S.prog;
        if (p->flags & MM_NAV_ON_ROUTE)
            snprintf(where, sizeof where, "%s", p->flags & MM_NAV_ARRIVED ? "ARRIVED" : "on route");
        else
            snprintf(where, sizeof where, "%s %.0f m", p->flags & MM_NAV_OFF_ROUTE ? "LEFT ROUTE" : "off route",
                     p->dist_m);
        snprintf(L[4], APP_STAT_LEN, "drive: %.1f of %.1f km, %.0f min left | %s | rerouted %dx", p->done_m / 1000.0,
                 (p->done_m + p->left_m) / 1000.0, p->left_s / 60.0, where, S.reroutes);
    } else
        snprintf(L[4], APP_STAT_LEN, "drive: %s", S.route.n ? "no fix on the route yet" : "no route");

    /* 6: traffic: the events found on the roads, of those given, and what is on the route ahead */
    char ahead[64] = "nothing";
    if (S.have_ahead) {
        char c[24] = "", j[40] = "";
        if (S.ahead.closed_m >= 0.0f) snprintf(c, sizeof c, "closed in %.1f km", S.ahead.closed_m / 1000.0);
        if (S.ahead.slow_m >= 0.0f)
            snprintf(j, sizeof j, "%sjam in %.1f km, +%.0f min", c[0] ? ", " : "", S.ahead.slow_m / 1000.0,
                     S.ahead.delay_s / 60.0);
        if (c[0] || j[0]) snprintf(ahead, sizeof ahead, "%s%s", c, j);
    }
    /* the km of lines looked for on the roads, and the lines beyond APP_TRAFFIC_TOTAL_M of them */
    char over[24] = "";
    if (S.n_over) snprintf(over, sizeof over, ", %d LEFT OUT", S.n_over);
    snprintf(L[5], APP_STAT_LEN, "traffic: %d of %d on roads, %d km%s | ahead: %s%s", S.n_tev,
             S.n_tev + S.n_unmatched + S.n_far + S.n_over, (int)(S.traffic_m / 1000.0f), over, ahead,
             S.offer ? " | NEW ROUTE OFFERED" : "");
}
