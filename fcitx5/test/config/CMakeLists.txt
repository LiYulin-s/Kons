# SPDX-License-Identifier: GPL-3.0-or-later
cmake_minimum_required(VERSION 3.28)
project(KonsFcitxConfigRegression LANGUAGES CXX)

# Configure against the patched private development prefix, not host Fcitx:
# cmake -S fcitx5/test/config -B fcitx5/build/config-regression \
#   -DCMAKE_PREFIX_PATH=<private-development-prefix> \
#   -DKONS_FCITX_RUNTIME=<absolute-staged-runtime-prefix>
# Build and run CTest only after the parent native integration has completed.
find_package(Fcitx5Core 5.1.22 EXACT CONFIG REQUIRED)
find_package(Threads REQUIRED)

set(KONS_FCITX_RUNTIME "" CACHE PATH "Staged pinned Kons Fcitx runtime")
if(NOT IS_ABSOLUTE "${KONS_FCITX_RUNTIME}" OR
   NOT EXISTS "${KONS_FCITX_RUNTIME}/bin/kons-fcitx5")
    message(FATAL_ERROR "KONS_FCITX_RUNTIME must be an absolute, fully staged private runtime")
endif()

add_executable(kons-fcitx-config-regression config-preservation.cpp)
target_compile_features(kons-fcitx-config-regression PRIVATE cxx_std_20)
target_link_libraries(kons-fcitx-config-regression PRIVATE Fcitx5::Config Threads::Threads)

add_executable(kons-fcitx-profile-regression profile-preservation.cpp)
target_compile_features(kons-fcitx-profile-regression PRIVATE cxx_std_20)
target_link_libraries(kons-fcitx-profile-regression PRIVATE Fcitx5::Core)

# Missing private APIs fail compilation instead of accidentally testing a host
# version with matching SONAMEs. Keep runtime resolution private as well.
foreach(target kons-fcitx-config-regression kons-fcitx-profile-regression)
    set_target_properties(${target} PROPERTIES
        BUILD_RPATH "${KONS_FCITX_RUNTIME}/lib"
        BUILD_RPATH_USE_ORIGIN FALSE)
endforeach()

enable_testing()
add_test(NAME config-preservation COMMAND kons-fcitx-config-regression)
foreach(scenario roundtrip missing invalid-empty invalid-layout invalid-input-method
                 invalid-syntax invalid-dangling-symlink invalid-directory
                 invalid-permissions invalid-addon-constraint
                 reload-rollback save-failure)
    add_test(NAME profile-${scenario}
        COMMAND kons-fcitx-profile-regression "${KONS_FCITX_RUNTIME}" "${scenario}")
endforeach()
