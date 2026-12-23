cmake_minimum_required(VERSION 3.22)
project(lami_adb_pairing LANGUAGES CXX)

find_package(boringssl REQUIRED CONFIG)

add_library(lami_adb_pairing SHARED pairing_crypto.cpp)
target_compile_features(lami_adb_pairing PRIVATE cxx_std_17)
target_compile_options(lami_adb_pairing PRIVATE -fvisibility=hidden -Wall -Wextra)
target_link_options(lami_adb_pairing PRIVATE -Wl,--exclude-libs,ALL)
target_link_libraries(lami_adb_pairing PRIVATE boringssl::crypto_static)
