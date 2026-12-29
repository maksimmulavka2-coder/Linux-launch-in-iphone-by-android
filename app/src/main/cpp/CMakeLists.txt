cmake_minimum_required(VERSION 3.22.1)
project("orchard_usb" C)

find_library(log-lib log)

add_library(orchard_usb SHARED orchard_usb.c)
target_link_libraries(orchard_usb ${log-lib})

set(GASTER_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/gaster")
if(EXISTS "${GASTER_DIR}/gaster.c")
    add_library(orchard_checkm8 SHARED
            checkm8_jni.c
            shim/usbdevfs_shim.c
            "${GASTER_DIR}/lzfse.c")
    target_include_directories(orchard_checkm8 PRIVATE shim "${GASTER_DIR}")
    target_compile_definitions(orchard_checkm8 PRIVATE HAVE_LIBUSB=1)
    target_compile_options(orchard_checkm8 PRIVATE
            -Wno-unused-function -Wno-unused-parameter -Wno-unused-variable -Wno-format)
    target_link_libraries(orchard_checkm8 ${log-lib})
else()
    message(WARNING "gaster не найден в third_party/gaster — модуль checkm8 пропущен")
endif()
