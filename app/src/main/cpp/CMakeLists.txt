cmake_minimum_required(VERSION 3.22.1)
project(protected_egl_probe)

add_library(protected_egl_probe SHARED
    protected_egl_probe.cpp
)

find_library(egl-lib EGL)
find_library(log-lib log)

target_link_libraries(protected_egl_probe
    ${egl-lib}
    ${log-lib}
)
