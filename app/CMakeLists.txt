cmake_minimum_required(VERSION 3.22.1)
project("retrocalc")

# ✅ Modern C++ med STL
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_ANDROID_STL_TYPE c++_static)


set(PACKAGE_VERSION "1.0")
add_definitions(-DPACKAGE_VERSION="${PACKAGE_VERSION}")
add_definitions(-DRETROCALC_INTERNAL)  # Tidigare: -DTILEM_INTERNAL

# Files
file(GLOB_RECURSE TILEM_WRAPPER      "src/main/cpp/wrapper/*.cpp")
file(GLOB_RECURSE TILEM_EMU          "src/main/c/emu/*.c")
file(GLOB_RECURSE TILEM_C_COMPAT     "src/main/cpp/common/c_compat/*.c")

file(GLOB_RECURSE TILEM_CPP_COMMON   "src/main/cpp/common/cpp/*.cpp")
file(GLOB_RECURSE TILEM_WRAPPER_C    "src/main/cpp/wrapper/*.c")

set(TILEM_SOURCES ${TILEM_WRAPPER})
list(APPEND TILEM_SOURCES
    ${TILEM_EMU}
    ${TILEM_C_COMPAT}
    ${TILEM_CPP_COMMON}
    src/main/cpp/wrapper/tilem_jni_state.cpp
)

# libraries
add_library(retrocalc SHARED ${TILEM_SOURCES})

include_directories(
    ${CMAKE_SOURCE_DIR}/src/main/cpp/wrapper
    ${CMAKE_SOURCE_DIR}/src/main/cpp/common/c_compat
    ${CMAKE_SOURCE_DIR}/src/main/cpp
    ${CMAKE_SOURCE_DIR}/src/main/c/emu
    ${CMAKE_SOURCE_DIR}/app/src/main/c
)

# include paths
target_include_directories(retrocalc PRIVATE
    "${CMAKE_SOURCE_DIR}/app/src/main/c"
    "${CMAKE_SOURCE_DIR}/src/main/c/emu"
    "${CMAKE_SOURCE_DIR}/src/main/c/emu/x3"
    "${CMAKE_SOURCE_DIR}/src/main/cpp/wrapper"
    "${CMAKE_SOURCE_DIR}/src/main/cpp/common/c_compat"
    "${CMAKE_SOURCE_DIR}/src/main/cpp/common/cpp"
    "${CMAKE_SOURCE_DIR}/src/main/cpp"
)

# Android logging
find_library(log-lib log)
target_link_libraries(retrocalc ${log-lib})
