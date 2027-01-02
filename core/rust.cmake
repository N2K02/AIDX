# Build our dependency-free Rust framing archive for the same architecture as
# aidx_core. Cargo uses the repository's pinned rust-toolchain.toml and lockfile.
# Static linkage does not add a second Android shared library or runtime.
find_program(AIDX_CARGO cargo HINTS "$ENV{CARGO_HOME}/bin" "$ENV{HOME}/.cargo/bin" REQUIRED)
set(AIDX_RUST_DIR "${CMAKE_CURRENT_LIST_DIR}/rust")
set(AIDX_RUST_ROOT "${CMAKE_CURRENT_LIST_DIR}/..")
set(AIDX_RUST_BUILD "${CMAKE_CURRENT_BINARY_DIR}/rust-target")
set(AIDX_RUST_TARGET_ARGS "")
set(AIDX_RUST_PROFILE_DIR "${AIDX_RUST_BUILD}/release")
if(ANDROID)
  if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(AIDX_RUST_TARGET aarch64-linux-android)
  elseif(ANDROID_ABI STREQUAL "x86_64")
    set(AIDX_RUST_TARGET x86_64-linux-android)
  else()
    message(FATAL_ERROR "No Rust bitstream target for Android ABI=${ANDROID_ABI}")
  endif()
  set(AIDX_RUST_TARGET_ARGS --target "${AIDX_RUST_TARGET}")
  set(AIDX_RUST_PROFILE_DIR "${AIDX_RUST_BUILD}/${AIDX_RUST_TARGET}/release")
endif()
set(AIDX_RUST_ARCHIVE "${AIDX_RUST_PROFILE_DIR}/${CMAKE_STATIC_LIBRARY_PREFIX}aidx_bitstream${CMAKE_STATIC_LIBRARY_SUFFIX}")
add_custom_command(
  OUTPUT "${AIDX_RUST_ARCHIVE}"
  COMMAND "${AIDX_CARGO}" build --release --locked --offline
          --manifest-path "${AIDX_RUST_DIR}/Cargo.toml"
          --target-dir "${AIDX_RUST_BUILD}" ${AIDX_RUST_TARGET_ARGS}
  WORKING_DIRECTORY "${AIDX_RUST_ROOT}"
  DEPENDS "${AIDX_RUST_ROOT}/rust-toolchain.toml" "${AIDX_RUST_DIR}/Cargo.toml"
          "${AIDX_RUST_DIR}/Cargo.lock" "${AIDX_RUST_DIR}/src/lib.rs" "${AIDX_RUST_DIR}/src/learner.rs" "${AIDX_RUST_DIR}/src/speech_cut.rs" "${AIDX_RUST_DIR}/src/intro.rs" "${AIDX_RUST_DIR}/src/utf8.rs"
  COMMENT "Build bounded Rust NAL/RBSP and AI math" VERBATIM)
add_custom_target(aidx_bitstream_build DEPENDS "${AIDX_RUST_ARCHIVE}")
add_library(aidx_bitstream STATIC IMPORTED GLOBAL)
set_property(TARGET aidx_bitstream PROPERTY IMPORTED_LOCATION "${AIDX_RUST_ARCHIVE}")
add_dependencies(aidx_bitstream aidx_bitstream_build)
