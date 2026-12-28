cmake_minimum_required(VERSION 3.22.1)
project("orchard_usb" C)

add_library(orchard_usb SHARED orchard_usb.c)

find_library(log-lib log)
target_link_libraries(orchard_usb ${log-lib})
