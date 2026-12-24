cmake_minimum_required(VERSION 3.22.1)

# USB exclusive output engine vendored from NeriPlayer (GPL-3.0 / NeriPlayer Native Attribution License).
# The sources (usb/, third_party/libusb/, cmake/) are populated at build time by
# scripts/vendor_neriusb.sh; only this build entry file is tracked here.
project(neri_usb_bridge LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

# MeloX's parent CMakeLists injects MeCab's include dirs globally via include_directories(),
# and MeCab ships its own config.h. Prepend libusb's directory so <config.h> resolves to libusb's.
include_directories(BEFORE "${CMAKE_CURRENT_SOURCE_DIR}/third_party/libusb")

include(cmake/NeriNativeCompileOptions.cmake)
add_subdirectory(third_party/libusb)
add_subdirectory(usb)

# JNI entry points have no native callers, so link every bridge object explicitly.
add_library(neri_native SHARED $<TARGET_OBJECTS:neri_usb_android>)
set_target_properties(neri_native PROPERTIES OUTPUT_NAME "_neri")

find_library(NERI_LOG_LIBRARY log REQUIRED)
find_library(NERI_DL_LIBRARY dl REQUIRED)

target_link_libraries(
    neri_native
    PRIVATE
    neri_usb_core
    neri_libusb
    android
    ${NERI_LOG_LIBRARY}
    ${NERI_DL_LIBRARY}
)

set(NERI_NATIVE_EXPORTS "${CMAKE_CURRENT_SOURCE_DIR}/cmake/NeriNativeExports.map")
set_property(TARGET neri_native APPEND PROPERTY LINK_DEPENDS "${NERI_NATIVE_EXPORTS}")
target_link_options(
    neri_native
    PRIVATE
    "-Wl,--version-script=${NERI_NATIVE_EXPORTS}"
    -Wl,-z,max-page-size=16384
    "$<$<NOT:$<CONFIG:Debug>>:-Wl,--gc-sections>"
)