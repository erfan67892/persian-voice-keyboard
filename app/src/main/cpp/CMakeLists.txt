cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_jni LANGUAGES C CXX)

set(TINYASR_PREBUILT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}")
set(TINYASR_STATIC_LIB "${TINYASR_PREBUILT_DIR}/libtinyasr.a")

if(NOT EXISTS "${TINYASR_STATIC_LIB}")
    message(FATAL_ERROR
        "Missing prebuilt static library: ${TINYASR_STATIC_LIB}\n"
        "Build tinyasr for arm64-v8a with:\n"
        "  cargo build --release --target aarch64-linux-android --features c-api\n"
        "and copy target/aarch64-linux-android/release/libtinyasr.a to ${TINYASR_STATIC_LIB}"
    )
endif()

add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES
    IMPORTED_LOCATION "${TINYASR_STATIC_LIB}"
    INTERFACE_INCLUDE_DIRECTORIES "${CMAKE_CURRENT_SOURCE_DIR}/include"
)

add_library(tinyasr_jni SHARED
    native-lib.cpp
)

target_include_directories(tinyasr_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/include"
)

target_link_options(tinyasr_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
)

find_library(log-lib log)

target_link_libraries(tinyasr_jni
    tinyasr
    ${log-lib}
    m
    dl
)
