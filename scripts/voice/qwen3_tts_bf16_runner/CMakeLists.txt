cmake_minimum_required(VERSION 3.24)
project(lami_qwen_bf16_runner LANGUAGES C CXX ASM)

# Android's private XNNPACK delegate pool; custom BF16 projections continue to
# use each PredictorSession's independently configured pool. Keep production's
# existing four-thread setting unless an explicit comparison build requests it.
set(LAMI_QWEN_BF16_DELEGATE_THREADS "4" CACHE STRING "Android BF16 XNNPACK delegate threads (1-8)")
if(NOT LAMI_QWEN_BF16_DELEGATE_THREADS MATCHES "^[1-8]$")
  message(FATAL_ERROR "LAMI_QWEN_BF16_DELEGATE_THREADS must be an integer from 1 to 8")
endif()

# Experimental arithmetic is opt-in. It changes activation precision/reduction
# order and therefore requires numerical and full-utterance validation.
set(LAMI_QWEN_BF16_LINEAR_KERNEL "exact" CACHE STRING "Projection arithmetic: exact, bf16-dot, bf16-dot2, q8_0, q6_k, q5_k, q4_k")
if(NOT LAMI_QWEN_BF16_LINEAR_KERNEL MATCHES "^(exact|bf16-dot|bf16-dot2|q8_0|q6_k|q5_k|q4_k)$")
  message(FATAL_ERROR "Unknown LAMI_QWEN_BF16_LINEAR_KERNEL")
endif()

option(LAMI_QWEN_BF16_RUNNER_NATIVE_HOST "Use the host's instruction set for diagnostic benchmarks" OFF)
option(LAMI_QWEN_ENABLE_GGML "Enable experimental GGML quantized projection kernels" OFF)
option(LAMI_QWEN_QUANT_CACHE "Android: read-only quantized sidecars adjacent to the model" OFF)
if(LAMI_QWEN_QUANT_CACHE AND
    (NOT LAMI_QWEN_ENABLE_GGML OR NOT LAMI_QWEN_BF16_LINEAR_KERNEL MATCHES "^q"))
  message(FATAL_ERROR "LAMI_QWEN_QUANT_CACHE requires an explicitly selected GGML quantized kernel")
endif()
set(LAMI_QWEN_GGML_ROOT "" CACHE PATH "Pinned GGML source root, or llama.cpp checkout containing ggml")
if(LAMI_QWEN_BF16_LINEAR_KERNEL MATCHES "^q" AND NOT LAMI_QWEN_ENABLE_GGML)
  message(FATAL_ERROR "GGML kernel selection requires LAMI_QWEN_ENABLE_GGML=ON")
endif()

# Build GGML from the caller's pinned checkout. Its target dependencies carry
# Threads/math/dl requirements, including for static Android libraries. The
# function scope prevents BUILD_SHARED_LIBS from changing ExecuTorch settings.
function(lami_qwen_configure_ggml)
  set(ggml_source "${LAMI_QWEN_GGML_ROOT}")
  if(EXISTS "${ggml_source}/ggml/CMakeLists.txt")
    set(ggml_source "${ggml_source}/ggml")
  endif()
  if(NOT EXISTS "${ggml_source}/include/ggml-cpu.h")
    message(FATAL_ERROR "Set LAMI_QWEN_GGML_ROOT to a compatible pinned GGML source checkout")
  endif()
  # Sidecar ABI is pinned to the same source revision as ggml_quant_cache.h.
  execute_process(COMMAND git -C "${ggml_source}" rev-parse HEAD
    OUTPUT_VARIABLE ggml_revision OUTPUT_STRIP_TRAILING_WHITESPACE RESULT_VARIABLE ggml_git_status)
  if(NOT ggml_git_status EQUAL 0 OR NOT ggml_revision STREQUAL "2da668617612d2df773f966e3b0ee22dc2beef7b")
    message(FATAL_ERROR "GGML sidecar ABI requires pinned revision 2da668617612d2df773f966e3b0ee22dc2beef7b")
  endif()
  set(BUILD_SHARED_LIBS OFF)
  set(CMAKE_POSITION_INDEPENDENT_CODE ON)
  set(GGML_CPU ON)
  set(GGML_BACKEND_DL OFF)
  set(GGML_CPU_ALL_VARIANTS OFF)
  set(GGML_BUILD_TESTS OFF)
  set(GGML_BUILD_EXAMPLES OFF)
  set(GGML_OPENMP OFF)
  set(GGML_CPU_KLEIDIAI OFF)
  set(GGML_CPU_HBM OFF)
  set(GGML_CPU_REPACK OFF)
  set(GGML_ACCELERATE OFF)
  set(GGML_LLAMAFILE OFF)
  foreach(backend IN ITEMS BLAS CANN CUDA HIP METAL MUSA RPC VIRTGPU
      SYCL VULKAN WEBGPU ZDNN OPENCL HEXAGON ZENDNN OPENVINO)
    set(GGML_${backend} OFF)
  endforeach()
  if(CMAKE_CROSSCOMPILING)
    set(GGML_NATIVE OFF)
    if(ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
      # ggml_quant_linear.h checks ASIMDDP before any GGML call.
      set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod")
    endif()
  else()
    set(GGML_NATIVE ${LAMI_QWEN_BF16_RUNNER_NATIVE_HOST})
  endif()
  add_subdirectory("${ggml_source}" "${CMAKE_CURRENT_BINARY_DIR}/ggml" EXCLUDE_FROM_ALL)
  add_library(lami_qwen_ggml INTERFACE)
  target_compile_definitions(lami_qwen_ggml INTERFACE LAMI_QWEN_ENABLE_GGML=1)
  if(NOT EXISTS "${EXECUTORCH_ROOT}/third-party/flatcc/external/hash/xxhash.h")
    message(FATAL_ERROR "Pinned ExecuTorch xxHash header is required for sidecar checksums")
  endif()
  target_include_directories(lami_qwen_ggml INTERFACE
    "${EXECUTORCH_ROOT}/third-party/flatcc/external/hash")
  target_link_libraries(lami_qwen_ggml INTERFACE ggml-cpu ggml-base)
endfunction()

function(lami_qwen_attach_ggml target)
  if(LAMI_QWEN_ENABLE_GGML)
    target_link_libraries(${target} PRIVATE lami_qwen_ggml)
  endif()
endfunction()

set(EXECUTORCH_ROOT "" CACHE PATH "ExecuTorch 1.4 source with its XNNPACK dependencies")
if(NOT EXISTS "${EXECUTORCH_ROOT}/runtime/kernel/operator_registry.h")
  message(FATAL_ERROR "Set EXECUTORCH_ROOT to the ExecuTorch source directory")
endif()

set(EXECUTORCH_BUILD_XNNPACK ON CACHE BOOL "")
set(EXECUTORCH_BUILD_PTHREADPOOL ON CACHE BOOL "")
set(EXECUTORCH_BUILD_EXTENSION_MODULE ON CACHE BOOL "")
set(EXECUTORCH_BUILD_EXTENSION_NAMED_DATA_MAP ON CACHE BOOL "")
set(EXECUTORCH_BUILD_EXTENSION_TENSOR ON CACHE BOOL "")
set(EXECUTORCH_BUILD_KERNELS_OPTIMIZED ON CACHE BOOL "")
set(EXECUTORCH_BUILD_EXECUTOR_RUNNER OFF CACHE BOOL "")
set(EXECUTORCH_BUILD_ANDROID_JNI OFF CACHE BOOL "")
add_subdirectory("${EXECUTORCH_ROOT}" executorch)
if(LAMI_QWEN_ENABLE_GGML)
  lami_qwen_configure_ggml()
endif()

add_executable(lami_qwen_bf16_runner runner.cpp)
lami_qwen_attach_ggml(lami_qwen_bf16_runner)
target_compile_features(lami_qwen_bf16_runner PRIVATE cxx_std_20)
# Match the separate multiply and add used by the Android FP32 output heads.
target_compile_options(lami_qwen_bf16_runner PRIVATE -ffp-contract=off)
if(LAMI_QWEN_BF16_RUNNER_NATIVE_HOST AND NOT CMAKE_CROSSCOMPILING)
  target_compile_options(lami_qwen_bf16_runner PRIVATE -march=native)
endif()
target_link_libraries(lami_qwen_bf16_runner PRIVATE
  extension_module extension_tensor extension_threadpool executorch_kernels executorch_backends)

if(NOT ANDROID)
  add_library(lami_qwen_bf16_host SHARED EXCLUDE_FROM_ALL runner.cpp)
  lami_qwen_attach_ggml(lami_qwen_bf16_host)
  target_compile_features(lami_qwen_bf16_host PRIVATE cxx_std_20)
  target_compile_definitions(lami_qwen_bf16_host PRIVATE LAMI_QWEN_BF16_HOST_CAPI)
  target_compile_options(lami_qwen_bf16_host PRIVATE -ffp-contract=off
    -fvisibility=hidden -fvisibility-inlines-hidden)
  target_link_options(lami_qwen_bf16_host PRIVATE -Wl,--exclude-libs,ALL
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/host_c_api.exports")
  set_property(TARGET lami_qwen_bf16_host APPEND PROPERTY LINK_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/host_c_api.exports")
  if(LAMI_QWEN_BF16_RUNNER_NATIVE_HOST AND NOT CMAKE_CROSSCOMPILING)
    target_compile_options(lami_qwen_bf16_host PRIVATE -march=native)
  endif()
  target_link_libraries(lami_qwen_bf16_host PRIVATE
    extension_module extension_tensor extension_threadpool executorch_kernels executorch_backends)
endif()

if(ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
  # Keep the statically linked ExecuTorch registry and C++ symbols local to
  # these libraries. The app loads its stock ExecuTorch AAR independently.
  foreach(target IN ITEMS lami_qwen_bf16 lami_qwen_bf16_diagnostic)
    add_library(${target} SHARED EXCLUDE_FROM_ALL runner.cpp)
    lami_qwen_attach_ggml(${target})
    target_compile_features(${target} PRIVATE cxx_std_20)
    if(LAMI_QWEN_QUANT_CACHE)
      target_compile_definitions(${target} PRIVATE LAMI_QWEN_QUANT_CACHE=1)
    endif()
    target_compile_definitions(${target} PRIVATE LAMI_QWEN_BF16_JNI
      LAMI_QWEN_BF16_DELEGATE_THREADS=${LAMI_QWEN_BF16_DELEGATE_THREADS}
      LAMI_QWEN_BF16_LINEAR_KERNEL="${LAMI_QWEN_BF16_LINEAR_KERNEL}")
    target_compile_options(${target} PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden)
    target_link_options(${target} PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
    target_link_libraries(${target} PRIVATE
      extension_module extension_tensor extension_threadpool executorch_kernels executorch_backends)
  endforeach()
  target_compile_definitions(lami_qwen_bf16_diagnostic PRIVATE LAMI_QWEN_BF16_DIAGNOSTIC_JNI)
endif()
