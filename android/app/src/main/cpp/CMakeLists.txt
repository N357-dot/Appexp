cmake_minimum_required(VERSION 3.22.1)
project(core_tun2socks C)

set(THIRD_PARTY_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party")
set(HEV_DIR "${THIRD_PARTY_DIR}/hev-socks5-tunnel")
set(LWIP_DIR "${HEV_DIR}/third-part/lwip")

if(NOT EXISTS "${LWIP_DIR}/src/include/lwip/init.h")
    message(FATAL_ERROR "Missing lwip headers at ${LWIP_DIR}/src/include/lwip/init.h; check hev-socks5-tunnel submodules")
endif()

file(GLOB_RECURSE HEV_SRC "${HEV_DIR}/src/*.c")
list(FILTER HEV_SRC EXCLUDE REGEX ".*/main\\.c$")

file(GLOB_RECURSE LWIP_SRC
        "${LWIP_DIR}/src/core/*.c"
        "${LWIP_DIR}/src/netif/*.c"
)

add_library(core_tun2socks SHARED
        jni_bridge.c
        ${HEV_SRC}
        ${LWIP_SRC}
)

target_include_directories(core_tun2socks PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${HEV_DIR}/src
        ${HEV_DIR}/third-part/hev-task-system/src
        ${LWIP_DIR}/src/include
)

find_library(log-lib log)

target_link_libraries(core_tun2socks
        ${log-lib}
)