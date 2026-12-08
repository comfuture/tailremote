cmake_minimum_required(VERSION 3.22.1)
project(tailremote_android C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

get_filename_component(TAILRTC_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tailrtc" ABSOLUTE)
if(NOT EXISTS "${TAILRTC_DIR}/include/tailrtc.h")
    message(FATAL_ERROR "TailRTC sources not found at ${TAILRTC_DIR}")
endif()

# Same pinned Mbed TLS release and minimal config as tailrtc/scripts/build_mbedtls_min.sh.
# The tarball lands in the shared (git-ignored) tailrtc/.deps/cache so every ABI and the
# desktop builds reuse one verified download.
set(MBEDTLS_VERSION "3.6.4")
set(MBEDTLS_SHA256 "ec35b18a6c593cf98c3e30db8b98ff93e8940a8c4e690e66b41dfc011d678110")
set(MBEDTLS_TARBALL "${TAILRTC_DIR}/.deps/cache/mbedtls-${MBEDTLS_VERSION}.tar.bz2")
if(EXISTS "${MBEDTLS_TARBALL}")
    file(SHA256 "${MBEDTLS_TARBALL}" _cached_sha)
    if(NOT _cached_sha STREQUAL MBEDTLS_SHA256)
        file(REMOVE "${MBEDTLS_TARBALL}")
    endif()
endif()
if(NOT EXISTS "${MBEDTLS_TARBALL}")
    message(STATUS "Downloading Mbed TLS ${MBEDTLS_VERSION}")
    file(DOWNLOAD
        "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-${MBEDTLS_VERSION}/mbedtls-${MBEDTLS_VERSION}.tar.bz2"
        "${MBEDTLS_TARBALL}.tmp"
        EXPECTED_HASH SHA256=${MBEDTLS_SHA256}
        TLS_VERIFY ON
        STATUS _dl_status)
    list(GET _dl_status 0 _dl_code)
    if(NOT _dl_code EQUAL 0)
        file(REMOVE "${MBEDTLS_TARBALL}.tmp")
        message(FATAL_ERROR "Mbed TLS download failed: ${_dl_status}")
    endif()
    file(RENAME "${MBEDTLS_TARBALL}.tmp" "${MBEDTLS_TARBALL}")
endif()

set(MBEDTLS_CONFIG_FILE "${TAILRTC_DIR}/third_party/mbedtls_tailrtc_config.h" CACHE FILEPATH "" FORCE)
set(ENABLE_TESTING OFF CACHE BOOL "" FORCE)
set(ENABLE_PROGRAMS OFF CACHE BOOL "" FORCE)
set(USE_STATIC_MBEDTLS_LIBRARY ON CACHE BOOL "" FORCE)
set(USE_SHARED_MBEDTLS_LIBRARY OFF CACHE BOOL "" FORCE)
set(MBEDTLS_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)
set(DISABLE_PACKAGE_CONFIG_AND_INSTALL ON CACHE BOOL "" FORCE)

include(FetchContent)
FetchContent_Declare(mbedtls
    URL "${MBEDTLS_TARBALL}"
    URL_HASH SHA256=${MBEDTLS_SHA256})
FetchContent_MakeAvailable(mbedtls)

add_library(tailrtc STATIC
    "${TAILRTC_DIR}/src/slab.c"
    "${TAILRTC_DIR}/src/sdp.c"
    "${TAILRTC_DIR}/src/ice_stun.c"
    "${TAILRTC_DIR}/src/dtls.c"
    "${TAILRTC_DIR}/src/srtp_wrap.c"
    "${TAILRTC_DIR}/src/rtp_rtcp.c"
    "${TAILRTC_DIR}/src/bwe.c"
    "${TAILRTC_DIR}/src/sctp.c"
    "${TAILRTC_DIR}/src/tailrtc.c")
target_include_directories(tailrtc PUBLIC "${TAILRTC_DIR}/include" PRIVATE "${TAILRTC_DIR}/src")
target_compile_options(tailrtc PRIVATE -Wall -Wextra -Werror)
target_link_libraries(tailrtc PUBLIC mbedtls mbedx509 mbedcrypto m)

add_library(tailremote SHARED tailrtc_jni.c)
target_compile_options(tailremote PRIVATE -Wall -Wextra -Werror)
target_link_libraries(tailremote PRIVATE tailrtc log)
target_link_options(tailremote PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
