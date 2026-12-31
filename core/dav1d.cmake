# dav1d, the AV1 decoder of VideoLAN (BSD 2-clause), built from a fixed commit with its hand-written ARM code.
include(FetchContent)
include(CheckCSourceCompiles)
FetchContent_Declare(dav1d_src GIT_REPOSITORY https://github.com/videolan/dav1d GIT_TAG 6c7bee685677fd997a431302be4fea8ea4017606)  # 1.5.5
FetchContent_GetProperties(dav1d_src)
if(NOT dav1d_src_POPULATED)
  FetchContent_MakeAvailable(dav1d_src)  # has no CMakeLists.txt: this only downloads
endif()
set(D ${dav1d_src_SOURCE_DIR})
set(G ${CMAKE_CURRENT_BINARY_DIR}/dav1d)
file(MAKE_DIRECTORY ${G})

foreach(x X86 X86_64 AARCH64)
  set(ARCH_${x} 0)
endforeach()
set(HAVE_ASM 0)
set(LINES "")
if(CMAKE_SYSTEM_PROCESSOR MATCHES "aarch64|arm64")
  enable_language(ASM)
  set(ARCH_AARCH64 1)
  set(HAVE_ASM 1)
  set(level armv8-a)
  foreach(a armv8.2-a armv8.4-a armv8.6-a armv8.6-a+crc)
    string(MAKE_C_IDENTIFIER "AIDX_${a}" id)
    check_c_source_compiles("__asm__ (\".arch ${a}\\n\"); int main(void) { return 0; }" ${id})
    if(${id})
      set(level ${a})
    endif()
  endforeach()
  string(APPEND LINES "#define AS_ARCH_LEVEL ${level}\n#define PIC 3\n")
  foreach(pair "DOTPROD|udot v0.4s, v0.16b, v0.4b[0]" "I8MM|usdot v0.4s, v0.16b, v0.4b[0]" "SVE|whilelt p0.s, x0, x1" "SVE2|sqrdmulh z0.s, z0.s, z0.s")
    string(REGEX REPLACE "\\|.*" "" name ${pair})
    string(REGEX REPLACE "^[^|]*\\|" "" code ${pair})
    string(TOLOWER ${name} low)
    check_c_source_compiles("__asm__ (\".arch ${level}\\n.arch_extension ${low}\\n${code}\\n\"); int main(void) { return 0; }" AIDX_${name})
    if(AIDX_${name})
      set(v 1)
    else()
      set(v 0)
    endif()
    string(APPEND LINES "#define HAVE_${name} ${v}\n#define HAVE_AS_ARCHEXT_${name}_DIRECTIVE ${v}\n")
  endforeach()
elseif(CMAKE_SYSTEM_PROCESSOR MATCHES "x86_64|AMD64")
  set(ARCH_X86 1)
  set(ARCH_X86_64 1)
  find_program(NASM nasm)
  if(NASM AND NOT ANDROID)
    enable_language(ASM_NASM)
    set(HAVE_ASM 1)
    file(WRITE ${G}/config.asm "%define private_prefix dav1d\n%define ARCH_X86_64 1\n%define ARCH_X86_32 0\n%define PIC 1\n%define STACK_ALIGNMENT 16\n%define FORCE_VEX_ENCODING 0\n")
  endif()
endif()
if(ANDROID)
  set(AFFINITY 0)
else()
  set(AFFINITY 1)
endif()
file(CONFIGURE OUTPUT ${G}/config.h @ONLY CONTENT "#pragma once
#define ARCH_AARCH64 @ARCH_AARCH64@
#define ARCH_ARM 0
#define ARCH_X86 @ARCH_X86@
#define ARCH_X86_64 @ARCH_X86_64@
#define ARCH_X86_32 0
#define ARCH_PPC64LE 0
#define ARCH_RISCV 0
#define ARCH_RV32 0
#define ARCH_RV64 0
#define ARCH_LOONGARCH 0
#define ARCH_LOONGARCH32 0
#define ARCH_LOONGARCH64 0
#define HAVE_ASM @HAVE_ASM@
#define CONFIG_8BPC 1
#define CONFIG_16BPC 1
#define CONFIG_ASM_DEBUG 0
#define CONFIG_LOG 0
#define TRIM_DSP_FUNCTIONS 0
#define ENDIANNESS_BIG 0
#define HAVE_AS_FUNC 0
#define HAVE_AS_ARCH_DIRECTIVE @ARCH_AARCH64@
#define HAVE_CLOCK_GETTIME 1
#define HAVE_SIGACTION 1
#define HAVE_POSIX_MEMALIGN 1
#define HAVE_MEMALIGN 0
#define HAVE_ALIGNED_ALLOC 0
#define HAVE_DLSYM 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_UNISTD_H 1
#define HAVE_IO_H 0
#define HAVE_PTHREAD_NP_H 0
#define HAVE_GETAUXVAL 1
#define HAVE_ELF_AUX_INFO 0
#define HAVE_PTHREAD_GETAFFINITY_NP @AFFINITY@
#define HAVE_PTHREAD_SETAFFINITY_NP @AFFINITY@
#define HAVE_PTHREAD_SETNAME_NP 1
#define HAVE_PTHREAD_SET_NAME_NP 0
#define HAVE_C11_GENERIC 1
@LINES@")
file(WRITE ${G}/vcs_version.h "#define DAV1D_VERSION \"1.5.5\"\n")

set(src "")
foreach(f cdf cpu ctx data decode dequant_tables getbits intra_edge itx_1d lf_mask lib log mem msac obu pal picture qm ref refmvs scan tables thread_task warpmv wedge)
  list(APPEND src ${D}/src/${f}.c)
endforeach()
if(ARCH_AARCH64)
  list(APPEND src ${D}/src/arm/cpu.c)
  foreach(f itx lf_mask looprestoration_common msac refmvs cdef filmgrain ipred loopfilter looprestoration mc mc_dotprod cdef16 filmgrain16 ipred16 itx16 loopfilter16 looprestoration16 mc16 mc16_sve)
    list(APPEND src ${D}/src/arm/64/${f}.S)
  endforeach()
elseif(ARCH_X86)
  list(APPEND src ${D}/src/x86/cpu.c)
  if(HAVE_ASM)
    file(GLOB nasm ${D}/src/x86/*.asm)
    list(FILTER nasm EXCLUDE REGEX "_common.asm$")  # an include file
    list(APPEND src ${nasm})
  endif()
endif()
set(tmpl "")
foreach(f cdef_apply cdef fg_apply filmgrain ipred_prepare ipred itx lf_apply loopfilter looprestoration lr_apply mc recon)
  list(APPEND tmpl ${D}/src/${f}_tmpl.c)
endforeach()
set(objs "")
foreach(depth 8 16)
  add_library(dav1d_${depth} OBJECT ${tmpl})
  target_compile_definitions(dav1d_${depth} PRIVATE BITDEPTH=${depth})
  list(APPEND objs dav1d_${depth})
endforeach()
add_library(dav1d STATIC ${src} $<TARGET_OBJECTS:dav1d_8> $<TARGET_OBJECTS:dav1d_16>)
foreach(t dav1d ${objs})
  target_include_directories(${t} PRIVATE ${G} ${D} ${D}/include ${D}/src)
  target_compile_definitions(${t} PRIVATE _GNU_SOURCE)
  target_compile_options(${t} PRIVATE $<$<COMPILE_LANGUAGE:C>:-std=c11 -O3 -fomit-frame-pointer -ffast-math -w -fvisibility=hidden>)
  if(HAVE_ASM AND ARCH_X86)
    target_compile_options(${t} PRIVATE $<$<COMPILE_LANGUAGE:C>:-mstackrealign>)
  endif()
  set_target_properties(${t} PROPERTIES POSITION_INDEPENDENT_CODE ON)
endforeach()
target_include_directories(dav1d SYSTEM PUBLIC ${D}/include)
target_link_libraries(dav1d PUBLIC Threads::Threads ${CMAKE_DL_LIBS})
