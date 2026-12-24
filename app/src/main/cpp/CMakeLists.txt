cmake_minimum_required(VERSION 3.22.1)
project(nlink_jpeg C)

# FR-62：把 libjpeg-turbo 3.2.2 的「DCT 系数域转码」能力接进来，只为了一个用途 ——
# 无损裁剪 / 90° 整数倍转置（jpegtran 语义：不动量化表、不动熵编码后的系数）。
#
# 为什么不直接吃上游 CMakeLists：它在源码里写了 FATAL_ERROR，明确禁止 add_subdirectory
# （见其 CMakeLists.txt 第 40-70 行注释）。所以这里自己列源文件 + configure_file 生成三个配置头。
# 只编静态核心 + transupp，不编 turbojpeg/命令行工具/测试，也不开 SIMD（Android 上 nasm 不可用）。

set(LJT ${CMAKE_CURRENT_SOURCE_DIR}/libjpeg-turbo)

# ─── 生成 jconfig.h / jconfigint.h / jversion.h（与上游一致的值） ───
set(VERSION 3.2.2)
set(COPYRIGHT_YEAR "1991-2026")
set(LIBJPEG_TURBO_VERSION_NUMBER 3002002)
set(JPEG_LIB_VERSION 62)
set(C_ARITH_CODING_SUPPORTED 1)
set(D_ARITH_CODING_SUPPORTED 1)
set(BUILD "20261225")
set(HIDDEN "__attribute__((visibility(\"hidden\")))")
set(INLINE "__inline__ __attribute__((always_inline))")
set(THREAD_LOCAL "__thread")
set(HAVE_BUILTIN_CTZL 1)
set(SIMD_ARCHITECTURE NONE)
if(CMAKE_SIZEOF_VOID_P EQUAL 8)
  set(SIZE_T 8)
else()
  set(SIZE_T 4)
endif()

configure_file(${LJT}/src/jconfig.h.in ${CMAKE_CURRENT_BINARY_DIR}/jconfig.h)
configure_file(${LJT}/src/jconfigint.h.in ${CMAKE_CURRENT_BINARY_DIR}/jconfigint.h)
configure_file(${LJT}/src/jversion.h.in ${CMAKE_CURRENT_BINARY_DIR}/jversion.h)

# ─── 核心源文件（与上游 JPEG_SOURCES 同列；含 8/12/16 精度包装） ───
set(JPEG_SOURCES
  ${LJT}/src/jcapimin.c
  ${LJT}/src/wrapper/jcapistd-8.c ${LJT}/src/wrapper/jcapistd-12.c ${LJT}/src/wrapper/jcapistd-16.c
  ${LJT}/src/wrapper/jccoefct-8.c ${LJT}/src/wrapper/jccoefct-12.c
  ${LJT}/src/wrapper/jccolor-8.c ${LJT}/src/wrapper/jccolor-12.c ${LJT}/src/wrapper/jccolor-16.c
  ${LJT}/src/wrapper/jcdctmgr-8.c ${LJT}/src/wrapper/jcdctmgr-12.c
  ${LJT}/src/wrapper/jcdiffct-8.c ${LJT}/src/wrapper/jcdiffct-12.c ${LJT}/src/wrapper/jcdiffct-16.c
  ${LJT}/src/jchuff.c ${LJT}/src/jcicc.c ${LJT}/src/jcinit.c ${LJT}/src/jclhuff.c
  ${LJT}/src/wrapper/jclossls-8.c ${LJT}/src/wrapper/jclossls-12.c ${LJT}/src/wrapper/jclossls-16.c
  ${LJT}/src/wrapper/jcmainct-8.c ${LJT}/src/wrapper/jcmainct-12.c ${LJT}/src/wrapper/jcmainct-16.c
  ${LJT}/src/jcmarker.c ${LJT}/src/jcmaster.c ${LJT}/src/jcomapi.c ${LJT}/src/jcparam.c ${LJT}/src/jcphuff.c
  ${LJT}/src/wrapper/jcprepct-8.c ${LJT}/src/wrapper/jcprepct-12.c ${LJT}/src/wrapper/jcprepct-16.c
  ${LJT}/src/wrapper/jcsample-8.c ${LJT}/src/wrapper/jcsample-12.c ${LJT}/src/wrapper/jcsample-16.c
  ${LJT}/src/jctrans.c ${LJT}/src/jdapimin.c
  ${LJT}/src/wrapper/jdapistd-8.c ${LJT}/src/wrapper/jdapistd-12.c ${LJT}/src/wrapper/jdapistd-16.c
  ${LJT}/src/jdatadst.c ${LJT}/src/jdatasrc.c
  ${LJT}/src/wrapper/jdcoefct-8.c ${LJT}/src/wrapper/jdcoefct-12.c
  ${LJT}/src/wrapper/jdcolor-8.c ${LJT}/src/wrapper/jdcolor-12.c ${LJT}/src/wrapper/jdcolor-16.c
  ${LJT}/src/wrapper/jddctmgr-8.c ${LJT}/src/wrapper/jddctmgr-12.c
  ${LJT}/src/wrapper/jddiffct-8.c ${LJT}/src/wrapper/jddiffct-12.c ${LJT}/src/wrapper/jddiffct-16.c
  ${LJT}/src/jdhuff.c ${LJT}/src/jdicc.c ${LJT}/src/jdinput.c ${LJT}/src/jdlhuff.c
  ${LJT}/src/wrapper/jdlossls-8.c ${LJT}/src/wrapper/jdlossls-12.c ${LJT}/src/wrapper/jdlossls-16.c
  ${LJT}/src/wrapper/jdmainct-8.c ${LJT}/src/wrapper/jdmainct-12.c ${LJT}/src/wrapper/jdmainct-16.c
  ${LJT}/src/jdmarker.c ${LJT}/src/jdmaster.c
  ${LJT}/src/wrapper/jdmerge-8.c ${LJT}/src/wrapper/jdmerge-12.c
  ${LJT}/src/jdphuff.c
  ${LJT}/src/wrapper/jdpostct-8.c ${LJT}/src/wrapper/jdpostct-12.c ${LJT}/src/wrapper/jdpostct-16.c
  ${LJT}/src/wrapper/jdsample-8.c ${LJT}/src/wrapper/jdsample-12.c ${LJT}/src/wrapper/jdsample-16.c
  ${LJT}/src/jdtrans.c ${LJT}/src/jerror.c ${LJT}/src/jfdctflt.c
  ${LJT}/src/wrapper/jfdctfst-8.c ${LJT}/src/wrapper/jfdctfst-12.c
  ${LJT}/src/wrapper/jfdctint-8.c ${LJT}/src/wrapper/jfdctint-12.c
  ${LJT}/src/wrapper/jidctflt-8.c ${LJT}/src/wrapper/jidctflt-12.c
  ${LJT}/src/wrapper/jidctfst-8.c ${LJT}/src/wrapper/jidctfst-12.c
  ${LJT}/src/wrapper/jidctint-8.c ${LJT}/src/wrapper/jidctint-12.c
  ${LJT}/src/wrapper/jidctred-8.c ${LJT}/src/wrapper/jidctred-12.c
  ${LJT}/src/jmemmgr.c ${LJT}/src/jmemnobs.c ${LJT}/src/jpeg_nbits.c
  ${LJT}/src/wrapper/jquant1-8.c ${LJT}/src/wrapper/jquant1-12.c
  ${LJT}/src/wrapper/jquant2-8.c ${LJT}/src/wrapper/jquant2-12.c
  ${LJT}/src/wrapper/jutils-8.c ${LJT}/src/wrapper/jutils-12.c ${LJT}/src/wrapper/jutils-16.c
  ${LJT}/src/jaricom.c ${LJT}/src/jcarith.c ${LJT}/src/jdarith.c
  # transupp = jpegtran 的裁剪/转置实现（含 jcopy_markers_* 附加段拷贝）
  ${LJT}/src/transupp.c
)

add_library(nlink_jpeg SHARED
  nlink_jni.c
  nlink_jpegtran.c
  ${JPEG_SOURCES}
)

target_include_directories(nlink_jpeg PRIVATE ${LJT}/src ${CMAKE_CURRENT_BINARY_DIR} ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(nlink_jpeg PRIVATE -O2 -fvisibility=hidden)
