# SPDX-License-Identifier: GPL-3.0-or-later
cmake_minimum_required(VERSION 3.24)
project(kons-fcitx5 VERSION 1.0.0 LANGUAGES CXX)
include(GNUInstallDirs)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(KONS_FCITX_SOURCE "" CACHE PATH "Exact pinned Fcitx source checkout for keyboard chardata.h")
set(KONS_MODULE_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/../../.." CACHE PATH "Kons fcitx5 module source")
if(NOT EXISTS "${KONS_FCITX_SOURCE}/src/im/keyboard/chardata.h")
    message(FATAL_ERROR "KONS_FCITX_SOURCE must point to the pinned Fcitx 5.1.22 source tree")
endif()
foreach(package Fcitx5Utils Fcitx5Config Fcitx5Core)
    find_package(${package} 5.1.22 EXACT CONFIG REQUIRED
        PATHS "${CMAKE_INSTALL_PREFIX}/lib/cmake/${package}" NO_DEFAULT_PATH)
endforeach()
find_package(Fcitx5ModuleSpell 5.1.22 EXACT CONFIG REQUIRED
    PATHS "${CMAKE_INSTALL_PREFIX}/lib/cmake/Fcitx5ModuleSpell" NO_DEFAULT_PATH)
foreach(module QuickPhrase Unicode)
    find_package(Fcitx5Module${module} 5.1.22 EXACT CONFIG REQUIRED
        PATHS "${CMAKE_INSTALL_PREFIX}/lib/cmake/Fcitx5Module${module}" NO_DEFAULT_PATH)
endforeach()
find_package(nlohmann_json 3.2 REQUIRED)
find_package(Gettext REQUIRED)
find_package(Threads REQUIRED)

set(android_sources "${CMAKE_CURRENT_SOURCE_DIR}/vendor/fcitx5-android/app/src/main/cpp")
set(KONS_ANDROID_PO_DIR "${android_sources}/po")
add_subdirectory("${android_sources}/androidfrontend" androidfrontend)
add_subdirectory("${android_sources}/androidkeyboard" androidkeyboard)
add_subdirectory("${android_sources}/po" po)
target_include_directories(androidkeyboard PRIVATE "${KONS_FCITX_SOURCE}/src/im/keyboard")

add_executable(kons-fcitx5 main.cpp KonsHelper.cpp KonsProtocol.cpp FcitxController.cpp)
target_include_directories(kons-fcitx5 PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
target_link_libraries(kons-fcitx5 PRIVATE
    Fcitx5::Core Fcitx5::Config Fcitx5::Utils nlohmann_json::nlohmann_json Threads::Threads)
target_compile_options(kons-fcitx5 PRIVATE -Wall -Wextra -Wpedantic)
set_target_properties(kons-fcitx5 PROPERTIES
    INSTALL_RPATH "$ORIGIN/../lib"
    INSTALL_RPATH_USE_LINK_PATH FALSE
    BUILD_RPATH_USE_ORIGIN TRUE)
target_link_options(kons-fcitx5 PRIVATE "LINKER:--enable-new-dtags")
install(TARGETS kons-fcitx5 RUNTIME DESTINATION bin)
install(FILES "${KONS_MODULE_SOURCE}/protocol/kons-im-v1.json" DESTINATION share/kons)
