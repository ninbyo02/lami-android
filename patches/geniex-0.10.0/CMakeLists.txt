cmake_minimum_required(VERSION 3.22)
project(lami_geniex_android LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS ON)

# Match the Snapdragon variant of GenieX's Android build. The stock AAR
# supplies the runtime, accelerator libraries and DSP binaries.
add_compile_options(-march=armv8.7a+fp16+dotprod+i8mm -ffp-model=fast -fno-finite-math-only)
add_compile_definitions(_GNU_SOURCE)

set(LLAMA_SOURCE_DIR "${GENIEX_SOURCE_DIR}/third-party/llama.cpp")
foreach(library IN ITEMS geniex llama llama-common ggml ggml-base ggml-cpu ggml-opencl ggml-hexagon)
    add_library(${library} SHARED IMPORTED GLOBAL)
    set_target_properties(${library} PROPERTIES IMPORTED_LOCATION "${GENIEX_AAR_LIB_DIR}/lib${library}.so")
endforeach()

target_include_directories(ggml INTERFACE "${LLAMA_SOURCE_DIR}/ggml/include")
target_link_libraries(ggml INTERFACE ggml-base ggml-cpu ggml-opencl ggml-hexagon)
target_include_directories(llama INTERFACE "${LLAMA_SOURCE_DIR}/include")
target_link_libraries(llama INTERFACE ggml)
target_include_directories(llama-common INTERFACE "${LLAMA_SOURCE_DIR}/common")
target_link_libraries(llama-common INTERFACE llama)

set(LLAMA_BUILD_COMMON OFF)
set(LLAMA_BUILD_TOOLS OFF)
# Vendor hash normally applies llama.cpp's optional warning and sanitizer flags.
function(llama_add_compile_flags)
endfunction()
add_subdirectory("${LLAMA_SOURCE_DIR}/vendor" vendor)
target_link_libraries(llama-common INTERFACE vendor::nlohmann)

add_subdirectory("${LLAMA_SOURCE_DIR}/tools/mtmd" mtmd)
set_target_properties(mtmd PROPERTIES VERSION "" SOVERSION "")

set(COMMON_INCLUDE "${GENIEX_SOURCE_DIR}/sdk/include")
add_subdirectory("${GENIEX_SOURCE_DIR}/sdk/plugins/llama_cpp/src" llama-plugin)
target_compile_definitions(geniex_llama_cpp PRIVATE PROJECT_SOURCE_DIR="${GENIEX_SOURCE_DIR}/sdk")

install(FILES "$<TARGET_FILE:mtmd>" DESTINATION . RENAME libmtmd.so COMPONENT replacements)
install(FILES "$<TARGET_FILE:geniex_llama_cpp>" DESTINATION . RENAME libgeniex_plugin_llama_cpp.so COMPONENT replacements)
