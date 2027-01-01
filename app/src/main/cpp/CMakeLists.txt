cmake_minimum_required(VERSION 3.22.1)
project(inpaint_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(inpaint_native SHARED
    inpaint_native.cpp
)

target_compile_options(inpaint_native PRIVATE
    -O3
    -fno-exceptions
    -fno-rtti
    -fvisibility=hidden
    -Wall
    -Wextra
)

target_link_options(inpaint_native PRIVATE
    -Wl,-z,max-page-size=16384
)

find_library(log-lib log)
target_link_libraries(inpaint_native ${log-lib})
