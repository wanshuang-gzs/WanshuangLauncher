cmake_minimum_required(VERSION 3.18)
project(wanshuang_compat C)

add_library(wanshuang_compat SHARED compat.c)
target_link_libraries(wanshuang_compat log)
