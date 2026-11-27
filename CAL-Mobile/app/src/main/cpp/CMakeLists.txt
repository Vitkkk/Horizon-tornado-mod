cmake_minimum_required(VERSION 3.22)

project("cal_llama" VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED true)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED true)

# Configuração por ABI copiada de llama.cpp/examples/llama.android/lib/src/main/cpp/CMakeLists.txt
if(DEFINED ANDROID_ABI)
    message(STATUS "CAL: ABI Android ${ANDROID_ABI}")
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(GGML_SYSTEM_ARCH "ARM")
        set(GGML_CPU_KLEIDIAI ON)
        set(GGML_OPENMP ON)
    elseif(ANDROID_ABI STREQUAL "x86_64")
        set(GGML_SYSTEM_ARCH "x86")
        set(GGML_CPU_KLEIDIAI OFF)
        set(GGML_OPENMP OFF)
    else()
        message(FATAL_ERROR "ABI não suportada: ${ANDROID_ABI}")
    endif()
endif()

# llama.cpp fixado como submódulo git em CAL-Mobile/third_party/llama.cpp
set(LLAMA_SRC ${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/llama.cpp)
if(NOT EXISTS ${LLAMA_SRC}/CMakeLists.txt)
    message(FATAL_ERROR "llama.cpp não encontrado em ${LLAMA_SRC}. Rode: git submodule update --init --depth 1")
endif()
add_subdirectory(${LLAMA_SRC} build-llama)

add_library(cal_llama SHARED cal_llama.cpp)

target_include_directories(cal_llama PRIVATE
        ${LLAMA_SRC}
        ${LLAMA_SRC}/common
        ${LLAMA_SRC}/include
        ${LLAMA_SRC}/ggml/include
        ${LLAMA_SRC}/ggml/src)

if(ANDROID)
    target_link_libraries(cal_llama llama llama-common android log)
else()
    target_link_libraries(cal_llama llama llama-common)
endif()
