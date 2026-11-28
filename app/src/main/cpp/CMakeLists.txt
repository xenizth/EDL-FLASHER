cmake_minimum_required(VERSION 3.22.1)
project(edlusb C CXX)

# libusb is fetched at configure time (needs network + git). To build offline, pass
#   -DLIBUSB_SOURCE_DIR=/path/to/libusb-1.0.27   via externalNativeBuild arguments.
if(NOT LIBUSB_SOURCE_DIR)
    include(FetchContent)
    FetchContent_Declare(libusb_src
        GIT_REPOSITORY https://github.com/libusb/libusb.git
        GIT_TAG        v1.0.27
        GIT_SHALLOW    TRUE)
    FetchContent_GetProperties(libusb_src)
    if(NOT libusb_src_POPULATED)
        FetchContent_Populate(libusb_src)
    endif()
    set(LIBUSB_SOURCE_DIR ${libusb_src_SOURCE_DIR})
endif()

set(LU ${LIBUSB_SOURCE_DIR})

add_library(usb1.0 STATIC
    ${LU}/libusb/core.c
    ${LU}/libusb/descriptor.c
    ${LU}/libusb/hotplug.c
    ${LU}/libusb/io.c
    ${LU}/libusb/strerror.c
    ${LU}/libusb/sync.c
    ${LU}/libusb/os/events_posix.c
    ${LU}/libusb/os/linux_usbfs.c
    ${LU}/libusb/os/threads_posix.c
    ${LU}/libusb/os/linux_netlink.c)
# android/config.h is libusb's own Android build configuration
target_include_directories(usb1.0 PUBLIC ${LU}/android ${LU}/libusb)
target_compile_options(usb1.0 PRIVATE -Wno-unused-parameter -Wno-sign-compare)
target_link_libraries(usb1.0 log)

add_library(edlusb SHARED edlusb.cpp)
target_link_libraries(edlusb usb1.0 log)
target_link_options(edlusb PRIVATE -Wl,-z,max-page-size=16384)
