cmake_minimum_required(VERSION 3.22.1)
project(elder_whisper LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Always optimize ggml & whisper matrix kernels at -O3 even in debug APK builds!
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O3 -DNDEBUG -ffunction-sections -fdata-sections")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -DNDEBUG -ffunction-sections -fdata-sections")
set(CMAKE_C_FLAGS_DEBUG "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_DEBUG "-O3 -DNDEBUG")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_STATIC OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(WHISPER_ALL_WARNINGS OFF CACHE BOOL "" FORCE)
set(GGML_ALL_WARNINGS OFF CACHE BOOL "" FORCE)

# Enable ARMv8.2-A FP16 + SDOT integer dot-product SIMD on 64-bit ARM (Snapdragon 765G/865+, Tensor, etc.)
if (${ANDROID_ABI} STREQUAL "arm64-v8a")
    set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod" CACHE STRING "" FORCE)
endif()

set(LOCAL_WHISPER_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/whisper.cpp")
if (EXISTS "${LOCAL_WHISPER_DIR}/CMakeLists.txt")
    message(STATUS "Using local whisper.cpp at ${LOCAL_WHISPER_DIR}")
    add_subdirectory("${LOCAL_WHISPER_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/whisper_build" EXCLUDE_FROM_ALL)
else()
    include(FetchContent)
    FetchContent_Declare(
        whisper_cpp
        GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git
        GIT_TAG        master
        GIT_SHALLOW    TRUE
    )
    FetchContent_MakeAvailable(whisper_cpp)
endif()

find_library(LOG_LIB log)

add_library(elder_whisper SHARED elder_whisper_jni.cpp)

target_compile_options(elder_whisper PRIVATE -O3 -DNDEBUG -fvisibility=hidden -fvisibility-inlines-hidden)
target_link_options(elder_whisper PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)

target_link_libraries(elder_whisper PRIVATE whisper ggml ${LOG_LIB} android)
