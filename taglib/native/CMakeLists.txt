cmake_minimum_required(VERSION 3.22)
project(taglib_bridge LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(STAR_TAGLIB_JNI "Build the JVM/Android JNI adapter" ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "Build static official TagLib" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "Disable upstream tests" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "Disable upstream examples" FORCE)
set(BUILD_BINDINGS OFF CACHE BOOL "The Star bridge uses the official C++ API directly" FORCE)
option(WITH_ZLIB "Enable compressed TagLib metadata" ON)
set(VISIBILITY_HIDDEN ON CACHE BOOL "Keep bundled TagLib symbols private" FORCE)

foreach(feature APE ASF DSF MATROSKA MOD MP4 RIFF SHORTEN TRUEAUDIO VORBIS)
    set(WITH_${feature} ON CACHE BOOL "Enable official TagLib format support" FORCE)
endforeach()

if(WITH_ZLIB)
    find_package(ZLIB REQUIRED)
endif()
add_subdirectory(vendor/taglib taglib)

add_library(taglib_bridge_core STATIC taglib_bridge.cpp)
target_include_directories(taglib_bridge_core PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}")
target_include_directories(taglib_bridge_core PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/vendor/taglib/taglib"
    "${CMAKE_CURRENT_SOURCE_DIR}/vendor/taglib/taglib/toolkit"
    "${CMAKE_CURRENT_SOURCE_DIR}/vendor/taglib/taglib/mpeg/id3v2"
    "${CMAKE_CURRENT_SOURCE_DIR}/vendor/taglib/taglib/riff"
    "${CMAKE_CURRENT_BINARY_DIR}/taglib"
)
if(WITH_ZLIB)
    target_link_libraries(taglib_bridge_core PUBLIC tag ZLIB::ZLIB)
else()
    target_link_libraries(taglib_bridge_core PUBLIC tag)
endif()
set_target_properties(taglib_bridge_core PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES
    ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/lib"
)
set_target_properties(tag PROPERTIES
    ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/lib"
)

if(STAR_TAGLIB_JNI)
    add_library(taglib_bridge_jni SHARED jni.cpp)
    target_link_libraries(taglib_bridge_jni PRIVATE taglib_bridge_core)
    if(ANDROID)
        target_link_options(taglib_bridge_jni PRIVATE "-Wl,-z,max-page-size=16384")
    endif()
    if(NOT ANDROID)
        find_package(JNI REQUIRED)
        target_include_directories(taglib_bridge_jni PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
    set_target_properties(taglib_bridge_jni PROPERTIES
        CXX_VISIBILITY_PRESET hidden
        VISIBILITY_INLINES_HIDDEN YES
    )
endif()
