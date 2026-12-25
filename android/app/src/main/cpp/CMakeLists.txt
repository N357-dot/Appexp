cmake_minimum_required(VERSION 3.22.1)
project(core_tun2socks C)

set(HEV_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/hev-socks5-tunnel)

# Собираем исходники hev-socks5-tunnel (список .c файлов сверь с актуальной веткой репозитория)
file(GLOB_RECURSE HEV_SRC
        "${HEV_DIR}/src/*.c"
)
# Исключаем отдельный main.c, если он есть в репозитории движка
list(FILTER HEV_SRC EXCLUDE REGEX ".*/main\\.c$")

add_library(core_tun2socks SHARED
        jni_bridge.c
        ${HEV_SRC}
)

target_include_directories(core_tun2socks PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${HEV_DIR}/src
)

find_library(log-lib log)

target_link_libraries(core_tun2socks
        ${log-lib}
)