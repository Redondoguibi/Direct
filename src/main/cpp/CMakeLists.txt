cmake_minimum_required(VERSION 3.24)
project(direct_renderer LANGUAGES CXX)
include(CTest)

if(NOT WIN32)
    message(FATAL_ERROR "The Direct renderer native backend requires Windows.")
endif()

if(NOT JAVA_HOME)
    message(FATAL_ERROR "JAVA_HOME must point to the JDK used to run Gradle.")
endif()

add_library(direct_renderer SHARED dx12_gl_interop.cpp bc7_encoder.cpp terrain_packer.cpp phase0_present.cpp dx12_backend.cpp)
target_compile_features(direct_renderer PRIVATE cxx_std_17)
# The vertex packer must match Java's IEEE float results bit for bit: no FMA contraction.
set_source_files_properties(terrain_packer.cpp PROPERTIES COMPILE_OPTIONS "/fp:precise")
target_compile_definitions(direct_renderer PRIVATE WIN32_LEAN_AND_MEAN NOMINMAX)
target_include_directories(direct_renderer PRIVATE
    "${JAVA_HOME}/include"
    "${JAVA_HOME}/include/win32")
target_link_libraries(direct_renderer PRIVATE d3d11 d3d12 dxgi d3dcompiler dwmapi delayimp)
# Only the hybrid mode calls into d3d11.dll (D3D11On12CreateDevice): DX12 alone never loads it.
target_link_options(direct_renderer PRIVATE "/DELAYLOAD:d3d11.dll")
set_target_properties(direct_renderer PROPERTIES
    PREFIX ""
    OUTPUT_NAME "direct_renderer"
    RUNTIME_OUTPUT_DIRECTORY "${DIRECT_OUTPUT_DIR}"
    RUNTIME_OUTPUT_DIRECTORY_RELEASE "${DIRECT_OUTPUT_DIR}"
    RUNTIME_OUTPUT_DIRECTORY_DEBUG "${DIRECT_OUTPUT_DIR}")

if(BUILD_TESTING)
    add_executable(direct_native_smoke native_smoke.cpp)
    target_compile_features(direct_native_smoke PRIVATE cxx_std_17)
    target_compile_definitions(direct_native_smoke PRIVATE WIN32_LEAN_AND_MEAN NOMINMAX)
    target_link_libraries(direct_native_smoke PRIVATE d3d12 dxgi d3dcompiler)
    add_test(NAME direct_native_smoke COMMAND direct_native_smoke)
endif()

# Brute-force check of the shadow-caster culling (header only, no device): built with the renderer, run with
# build/native/direct/Release/direct_shadow_culling_test.exe.
add_executable(direct_shadow_culling_test shadow_culling_test.cpp)
target_compile_features(direct_shadow_culling_test PRIVATE cxx_std_17)
target_compile_definitions(direct_shadow_culling_test PRIVATE WIN32_LEAN_AND_MEAN NOMINMAX)
