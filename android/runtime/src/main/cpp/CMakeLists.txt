cmake_minimum_required(VERSION 3.18)
project(wanshuang_runtime C)

add_library(wanshuang_compat SHARED compat.c)
target_link_libraries(wanshuang_compat log)

add_library(wslcore SHARED wslcore.c)
target_link_libraries(wslcore log dl)
