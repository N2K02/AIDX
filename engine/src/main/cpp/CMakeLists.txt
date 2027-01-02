cmake_minimum_required(VERSION 3.22)
project(aidx C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../core ${CMAKE_BINARY_DIR}/core)
target_compile_options(aidx_core PRIVATE -O3)
add_library(aidx SHARED jni.cpp gpu.cpp npu.cpp boost.cpp intro_book_jni.cpp)
target_compile_options(aidx PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter)
target_link_libraries(aidx aidx_core android EGL GLESv3 dl m)
# The archive code is private to this JNI library. Exporting its C++ or Rust
# symbols prevents release section stripping and needlessly grows the APK.
target_link_options(aidx PRIVATE -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL -Wl,--gc-sections)

# Sound formats Android lacks. A library of its own, so the LGPL part can be replaced.
include(${CMAKE_CURRENT_SOURCE_DIR}/../../../../core/ffmpeg.cmake)
add_library(aidx_sound SHARED sound_jni.cpp sound.cpp voice.cpp)
set_source_files_properties(voice.cpp PROPERTIES COMPILE_OPTIONS -O3)
target_compile_options(aidx_sound PRIVATE -O2 -Wall)
target_link_libraries(aidx_sound ffmpeg_sound)
target_link_options(aidx_sound PRIVATE -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL -Wl,-Bsymbolic)

# Automatic subtitles (whisper.cpp, MIT). Fetched at build time from a fixed release.
include(FetchContent)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
if(ANDROID_ABI STREQUAL "arm64-v8a")
  # Every phone chip since about 2018. SpeechNative checks the CPU before loading this library.
  set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif()
FetchContent_Declare(whisper GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp GIT_TAG v1.9.6 GIT_SHALLOW TRUE)
FetchContent_MakeAvailable(whisper)
add_library(aidx_speech SHARED speech.cpp)
target_link_libraries(aidx_speech whisper)
target_link_options(aidx_speech PRIVATE -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL)
