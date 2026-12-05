# The driver the app was last adapted to. A build with another one stops here, in the APK
# build and in the host test alike (both CMakeLists.txt include this file); tools/build.py
# and export/export.py read the line below and stop before they start.
#
# After a change of the driver: read what changed (git log of the minimap project, the
# comments of its headers), adapt the app, run the checks, then set the new version here.
set(APP_DRIVER_VERSION "2026-12-05.9")

file(STRINGS "${MINIMAP_C_DIR}/minimap.h" DRIVER_VERSION_LINE
     REGEX "^#define[ \t]+MM_DRIVER_VERSION[ \t]+\"[^\"]*\"")
string(REGEX REPLACE "^#define[ \t]+MM_DRIVER_VERSION[ \t]+\"([^\"]*)\".*" "\\1"
       DRIVER_VERSION "${DRIVER_VERSION_LINE}")
if(NOT DRIVER_VERSION STREQUAL APP_DRIVER_VERSION)
  message(FATAL_ERROR
          "The minimap driver in ${MINIMAP_C_DIR} is version '${DRIVER_VERSION}', the app was "
          "adapted to '${APP_DRIVER_VERSION}'. Use that driver, or adapt the app and set "
          "APP_DRIVER_VERSION in app/src/main/cpp/driver_version.cmake.")
endif()
# asked again when the driver's header changes, not only at the first configuration
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${MINIMAP_C_DIR}/minimap.h")
