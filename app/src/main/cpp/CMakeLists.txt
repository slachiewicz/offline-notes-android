cmake_minimum_required(VERSION 3.31.6)
project(offlinenotes LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

include(FetchContent)

# Same flags as llama.cpp's own Android example (examples/llama.android).
set(GGML_SYSTEM_ARCH "ARM")
set(GGML_CPU_KLEIDIAI ON)
set(GGML_OPENMP ON)
set(GGML_NATIVE OFF)
# Without a target architecture ggml builds for plain armv8-a, with no dot-product
# or int8 matrix instructions, and quantized Whisper and LLM matrices run several
# times slower. The architecture comes from Gradle (property cpuArch); the app
# checks the phone has the matching features before it loads this library.
if (NOT OFFLINENOTES_CPU_ARCH)
    message(FATAL_ERROR "OFFLINENOTES_CPU_ARCH is not set; it comes from app/build.gradle.kts")
endif()
set(GGML_CPU_ARM_ARCH "${OFFLINENOTES_CPU_ARCH}" CACHE STRING "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

set(LLAMA_BUILD_COMMON   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL        OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)

FetchContent_Declare(llama
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG        v1.1.1
    GIT_SHALLOW    TRUE)
FetchContent_Declare(whisper
    GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git
    GIT_TAG        v1.9.6
    GIT_SHALLOW    TRUE)

# llama.cpp goes first and builds ggml; whisper.cpp sees the existing ggml
# target (its CMakeLists checks `if (NOT TARGET ggml)`) and reuses it, so the
# app ships one copy of ggml instead of two clashing ones.
FetchContent_MakeAvailable(llama)
FetchContent_MakeAvailable(whisper)

include(tinyasr.cmake)

add_library(offlinenotes SHARED jni.cpp tinyasr_jni.cpp)
target_link_libraries(offlinenotes PRIVATE llama whisper tinyasr android log)
