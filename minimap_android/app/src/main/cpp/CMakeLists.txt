# Native part of the app: the minimap C driver (compiled from the minimap project, not
# copied) and the app core with its JNI glue.
cmake_minimum_required(VERSION 3.18)
project(minimap_app C)
set(CMAKE_C_STANDARD 99)

if(NOT MINIMAP_C_DIR OR NOT EXISTS "${MINIMAP_C_DIR}/minimap.h")
  message(FATAL_ERROR "MINIMAP_C_DIR must point to minimap/c (got '${MINIMAP_C_DIR}')")
endif()
include(driver_version.cmake)   # stops with a driver of another version than the app's

# the driver as its own CMakeLists builds it, with navigation, always optimized: the
# renderer and the route search are far slower at -O0
add_library(minimap_driver STATIC
            ${MINIMAP_C_DIR}/minimap.c
            ${MINIMAP_C_DIR}/minimap_route.c
            ${MINIMAP_C_DIR}/minimap_nav.c)
target_include_directories(minimap_driver PUBLIC ${MINIMAP_C_DIR})
target_compile_definitions(minimap_driver PUBLIC MINIMAP_NAV=1)
target_compile_options(minimap_driver PRIVATE -O2 -Wall -Wextra -Wpedantic -fvisibility=hidden)

# our own files: a warning is an error (the driver's are the minimap project's to fix). Only
# the JNI functions are visible from outside the library (JNIEXPORT).
add_library(minimap_app SHARED app_core.c app_text.c app_search.c app_traffic.c app_stats.c jni_bridge.c)
target_compile_options(minimap_app PRIVATE -O2 -Wall -Wextra -Werror -fvisibility=hidden)
target_link_libraries(minimap_app minimap_driver m)
# 16 KiB pages (Android 15 and later devices)
target_link_options(minimap_app PRIVATE "-Wl,-z,max-page-size=16384")
