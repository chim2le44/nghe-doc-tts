cmake_minimum_required(VERSION 3.22.1)
project(sea_g2p_jni C)

add_library(sea_g2p_rs SHARED IMPORTED)
set_target_properties(sea_g2p_rs PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libsea_g2p_rs.so"
    IMPORTED_NO_SONAME TRUE
)

add_library(sea_g2p_jni SHARED sea_g2p_jni.c)

target_include_directories(sea_g2p_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/include"
)

target_compile_options(sea_g2p_jni PRIVATE -Wall -Wextra -Werror)

target_link_libraries(sea_g2p_jni PRIVATE
    sea_g2p_rs
)
