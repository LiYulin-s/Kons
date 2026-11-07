cmake_minimum_required(VERSION 3.20)
project(skiko_wl LANGUAGES CXX)

if(NOT DEFINED SKIA_DIR)
    message(FATAL_ERROR "SKIA_DIR must point at the extracted JetBrains Skia m150 release")
endif()
if(NOT DEFINED JAVA_HOME)
    message(FATAL_ERROR "JAVA_HOME must point at JDK 25")
endif()

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(PkgConfig REQUIRED)
pkg_check_modules(DBUS REQUIRED IMPORTED_TARGET dbus-1)

set(SKIKO_OUTPUT_DIR "${CMAKE_BINARY_DIR}/../native" CACHE PATH "Native library output directory")
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${SKIKO_OUTPUT_DIR}")
set(CMAKE_ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib")
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")

file(GLOB_RECURSE SKIKO_SOURCES CONFIGURE_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/*.cc"
    "${CMAKE_CURRENT_SOURCE_DIR}/*.cpp"
)

add_library(skiko-linux-x64 SHARED ${SKIKO_SOURCES})

target_include_directories(skiko-linux-x64 PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${CMAKE_CURRENT_SOURCE_DIR}/include"
    "${SKIA_DIR}"
    "${SKIA_DIR}/include"
    "${SKIA_DIR}/include/core"
    "${SKIA_DIR}/include/gpu"
    "${SKIA_DIR}/include/effects"
    "${SKIA_DIR}/include/pathops"
    "${SKIA_DIR}/include/utils"
    "${SKIA_DIR}/include/codec"
    "${SKIA_DIR}/include/svg"
    "${SKIA_DIR}/modules/jsonreader"
    "${SKIA_DIR}/modules/skottie/include"
    "${SKIA_DIR}/modules/skparagraph/include"
    "${SKIA_DIR}/modules/skshaper/include"
    "${SKIA_DIR}/modules/skunicode/include"
    "${SKIA_DIR}/modules/sksg/include"
    "${SKIA_DIR}/modules/svg/include"
    "${SKIA_DIR}/third_party/externals/harfbuzz/src"
    "${SKIA_DIR}/third_party/icu"
    "${SKIA_DIR}/third_party/externals/icu/source/common"
    "${JAVA_HOME}/include"
    "${JAVA_HOME}/include/linux"
)

target_compile_definitions(skiko-linux-x64 PRIVATE
    SK_ALLOW_STATIC_GLOBAL_INITIALIZERS=1
    SK_FORCE_DISTANCE_FIELD_TEXT=0
    SK_GAMMA_APPLY_TO_A8
    SK_GAMMA_SRGB
    SK_SCALAR_TO_FLOAT_EXCLUDED
    SK_SUPPORT_GPU=1
    SK_GANESH
    SK_GL
    SK_SHAPER_HARFBUZZ_AVAILABLE
    SK_UNICODE_AVAILABLE
    SK_SHAPER_UNICODE_AVAILABLE
    SK_SUPPORT_OPENCL=0
    SK_USING_THIRD_PARTY_ICU
    U_DISABLE_RENAMING=0
    U_DISABLE_VERSION_SUFFIX=1
    U_HAVE_LIB_SUFFIX=1
    U_LIB_SUFFIX_C_NAME=_skiko
    NDEBUG
    SK_BUILD_FOR_LINUX
    _GLIBCXX_USE_CXX11_ABI=0
    GL_GLEXT_PROTOTYPES
)

target_compile_options(skiko-linux-x64 PRIVATE
    -fPIC
    -fno-rtti
    -fno-exceptions
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -O3
)

set(SKIA_LIBS
    "${SKIA_DIR}/out/Release-linux-x64/libskia.a"
    "${SKIA_DIR}/out/Release-linux-x64/libskia_ganesh_ext.a"
    "${SKIA_DIR}/out/Release-linux-x64/libsvg.a"
    "${SKIA_DIR}/out/Release-linux-x64/libskparagraph.a"
    "${SKIA_DIR}/out/Release-linux-x64/libskshaper.a"
    "${SKIA_DIR}/out/Release-linux-x64/libskunicode_core.a"
    "${SKIA_DIR}/out/Release-linux-x64/libskunicode_icu.a"
    "${SKIA_DIR}/out/Release-linux-x64/libicu.a"
    "${SKIA_DIR}/out/Release-linux-x64/libharfbuzz.a"
    "${SKIA_DIR}/out/Release-linux-x64/libskresources.a"
    "${SKIA_DIR}/out/Release-linux-x64/libpng.a"
    "${SKIA_DIR}/out/Release-linux-x64/libjpeg.a"
    "${SKIA_DIR}/out/Release-linux-x64/libwebp.a"
    "${SKIA_DIR}/out/Release-linux-x64/libwebp_sse41.a"
    "${SKIA_DIR}/out/Release-linux-x64/libzlib.a"
    "${SKIA_DIR}/out/Release-linux-x64/libexpat.a"
    "${SKIA_DIR}/out/Release-linux-x64/libskottie.a"
    "${SKIA_DIR}/out/Release-linux-x64/libsksg.a"
    "${SKIA_DIR}/out/Release-linux-x64/libjsonreader.a"
)

foreach(skia_lib ${SKIA_LIBS})
    if(NOT EXISTS "${skia_lib}")
        message(FATAL_ERROR "Missing Skia static library: ${skia_lib}")
    endif()
endforeach()

target_link_options(skiko-linux-x64 PRIVATE
    -Wl,-z,relro,-z,now
    # Skia is linked statically; keep its implementation symbols internal to
    # this shared object, matching the upstream version-script behavior.
    -Wl,--exclude-libs,ALL
)

target_link_libraries(skiko-linux-x64 PRIVATE
    "-Wl,--start-group"
    ${SKIA_LIBS}
    "-Wl,--end-group"
    GL
    X11
    fontconfig
    PkgConfig::DBUS
)

set_target_properties(skiko-linux-x64 PROPERTIES
    PREFIX "lib"
    OUTPUT_NAME "skiko-linux-x64"
    POSITION_INDEPENDENT_CODE ON
)
