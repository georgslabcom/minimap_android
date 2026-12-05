/*
 * Every text of the app core that a user reads or hears, in English: one line per text. This
 * is the one place for them; the code names a text by its id (TXT_...) and never holds the
 * words itself.
 *
 * {0}, {1} and {2} stand for what the core puts in (a distance, a road's name, a number, as
 * text); another language may use them in another order. The words are used through
 * text() and text_put() of app_internal.h. Not here: the statistics lines (app_stats.c),
 * which are figures for the developer, and what is no language (a road's name, "|" between
 * the parts of an answer).
 *
 * A new text: a line here and its use in the code. The host test checks that every text is
 * well formed (tests/host: texts).
 */
#ifndef APP_TEXTS_H
#define APP_TEXTS_H

#define APP_TEXTS(T) \
    /* results of a call (app_err_text) */ \
    T(ERR_OK, "ok") \
    T(ERR_IO, "storage read failed") \
    T(ERR_FORMAT, "not a minimap file or corrupt") \
    T(ERR_VERSION, "unsupported format version") \
    T(ERR_FLAGS, "unknown required flag") \
    T(ERR_CRC, "checksum mismatch") \
    T(ERR_NOTILE, "no data in this tile") \
    T(ERR_LIMIT, "a limit or the cache is too small") \
    T(ERR_NOROAD, "no road near start or goal") \
    T(ERR_NOROUTE, "start and goal are not connected") \
    T(ERR_STOPPED, "the search took too long") \
    T(ERR_NOMAP, "no map loaded") \
    T(ERR_NOFIX, "waiting for a GPS fix") \
    T(ERR_NOENDS, "start or goal missing") \
    T(ERR_OTHER, "error") \
    /* map files: {0} how many; {0} the number of the error, {1} its text; {0}, {1} bits */ \
    T(MAP_TOO_MANY, "more than {0} maps: not opened") \
    T(MAP_UNREADABLE, "cannot read the file") \
    T(MAP_ERROR, "error {0}: {1}") \
    T(MAP_GRID, "coordinate grid ({0} bits) differs from the open maps ({1} bits)") \
    /* what a map has, listed with blanks between */ \
    T(MAP_ROUTING, "routing") \
    T(MAP_PLACES, "places") \
    T(MAP_ADDRESSES, "addresses") \
    T(MAP_ROADS_ONLY, "roads only") \
    /* a place found by the search: {0} its name, {1} its kind. The name must come first: the \
     * text is read again when it is typed or edited */ \
    T(PLACE_WITH_KIND, "{0} ({1})") \
    T(PLACE_CITY, "city") \
    T(PLACE_TOWN, "town") \
    T(PLACE_VILLAGE, "village") \
    /* the next manoeuvre, in lower case; {0} the road's name, or the number of the exit */ \
    T(GO_ARRIVE, "arrive at your destination") \
    T(GO_TURN, "turn") \
    T(GO_TURN_SLIGHT_LEFT, "turn slightly left") \
    T(GO_TURN_SLIGHT_RIGHT, "turn slightly right") \
    T(GO_TURN_LEFT, "turn left") \
    T(GO_TURN_RIGHT, "turn right") \
    T(GO_TURN_SHARP_LEFT, "turn sharply left") \
    T(GO_TURN_SHARP_RIGHT, "turn sharply right") \
    T(GO_KEEP_LEFT, "keep left") \
    T(GO_KEEP_RIGHT, "keep right") \
    T(GO_KEEP_STRAIGHT, "keep straight on") \
    T(GO_EXIT_LEFT, "take the exit on the left") \
    T(GO_EXIT_RIGHT, "take the exit on the right") \
    T(GO_EXIT, "take the exit") \
    T(GO_JOIN, "join {0}") \
    T(GO_JOIN_MAIN, "join the main road") \
    T(GO_ROUNDABOUT, "enter the roundabout") \
    T(GO_ROUNDABOUT_EXIT, "at the roundabout, take the {0} exit") \
    T(GO_NEXT_EXIT, "take the next exit") \
    T(GO_NTH_EXIT, "take the {0} exit") \
    T(GO_CONTINUE, "continue") \
    T(GO_CONTINUE_ONTO, "continue onto {0}") \
    /* {0} a manoeuvre of those above, {1} the road it leads onto */ \
    T(GO_ONTO, "{0} onto {1}") \
    /* the number of an exit: for 1, 2, 3 at the end of the number (not 11, 12, 13), and the rest */ \
    T(ORDINAL_1, "{0}st") \
    T(ORDINAL_2, "{0}nd") \
    T(ORDINAL_3, "{0}rd") \
    T(ORDINAL_N, "{0}th") \
    /* distances and times, {0} the number; on the screen and spoken */ \
    T(DECIMAL_POINT, ".") \
    T(SHOW_KM, "{0} km") \
    T(SHOW_M, "{0} m") \
    T(SAY_KM_ONE, "{0} kilometre") \
    T(SAY_KM, "{0} kilometres") \
    T(SAY_M, "{0} metres") \
    T(SAY_UNDER_A_MINUTE, "less than a minute") \
    T(SAY_MINUTE_ONE, "{0} minute") \
    T(SAY_MINUTES, "{0} minutes") \
    /* announcements. {0} a manoeuvre with its first letter in upper case; {0} a distance, \
     * {1} a manoeuvre; {0} the length of the route, {1} its time */ \
    T(SAY_NOW, "{0}.") \
    T(SAY_IN, "In {0}, {1}.") \
    T(SAY_ROUTE, "Route: {0}, {1}.") \
    T(SAY_NEW_ROUTE, "New route: {0}, {1}.") \
    T(SAY_ARRIVED, "You have arrived at your destination.") \
    T(SHOW_ARRIVED, "You have arrived") \
    /* traffic. {0} the distance to it, {1} the time it costs; {0} seconds */ \
    T(SAY_CLOSED_AHEAD, "Road closed ahead in {0}.") \
    T(SAY_JAM_AHEAD, "Traffic jam ahead in {0}, {1} delay.") \
    T(SAY_NEW_ROUTE_IN, "New route in {0} seconds.") \
    T(SAY_NO_WAY_ROUND, "No faster way round.")

#endif
