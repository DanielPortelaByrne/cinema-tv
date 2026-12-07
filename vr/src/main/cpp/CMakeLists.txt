cmake_minimum_required(VERSION 3.22.1)
project(cinema_vr LANGUAGES CXX)

# The Khronos OpenXR loader comes from its Maven AAR through prefab (see build.gradle.kts).
find_package(OpenXR REQUIRED CONFIG)

add_library(cinema_vr SHARED cinema_vr.cpp)
set_target_properties(cinema_vr PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
target_compile_options(cinema_vr PRIVATE -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden)
target_link_libraries(cinema_vr OpenXR::openxr_loader android log EGL GLESv3)
