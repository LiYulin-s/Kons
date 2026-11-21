# SPDX-License-Identifier: GPL-3.0-or-later
# Loaded immediately after every dependency's top-level project(). Resolve the
# pinned packages now with NO_DEFAULT_PATH, before an upstream find_package can
# consider a system Fcitx/LibIME installation.
if(NOT PROJECT_NAME STREQUAL "fcitx")
    foreach(package Fcitx5Utils Fcitx5Config Fcitx5Core)
        find_package(${package} 5.1.22 EXACT CONFIG REQUIRED
            PATHS "${CMAKE_INSTALL_PREFIX}/lib/cmake/${package}" NO_DEFAULT_PATH)
    endforeach()
    foreach(component Notifications QuickPhrase Spell Clipboard)
        set(package "Fcitx5Module${component}")
        find_package(${package} 5.1.22 EXACT CONFIG REQUIRED
            PATHS "${CMAKE_INSTALL_PREFIX}/lib/cmake/${package}" NO_DEFAULT_PATH)
    endforeach()
    if(PROJECT_NAME STREQUAL "fcitx5-chinese-addons")
        foreach(package LibIMECore LibIMEPinyin LibIMETable)
            find_package(${package} 1.1.16 EXACT CONFIG REQUIRED
                PATHS "${CMAKE_INSTALL_PREFIX}/lib/cmake/${package}" NO_DEFAULT_PATH)
        endforeach()
    endif()
endif()

function(kons_relocate_directory directory)
    get_property(targets DIRECTORY "${directory}" PROPERTY BUILDSYSTEM_TARGETS)
    foreach(target IN LISTS targets)
        get_target_property(type "${target}" TYPE)
        get_target_property(addon "${target}" FCITX_ADDON)
        if(type STREQUAL "MODULE_LIBRARY" OR addon)
            set(rpath "$ORIGIN/..")
        elseif(type STREQUAL "SHARED_LIBRARY")
            set(rpath "$ORIGIN")
        elseif(type STREQUAL "EXECUTABLE")
            set(rpath "$ORIGIN/../lib")
        else()
            continue()
        endif()
        set_target_properties("${target}" PROPERTIES
            INSTALL_RPATH "${rpath}"
            INSTALL_RPATH_USE_LINK_PATH FALSE
            BUILD_RPATH_USE_ORIGIN TRUE
            BUILD_WITH_INSTALL_RPATH FALSE
            SKIP_BUILD_RPATH FALSE)
        target_link_options("${target}" PRIVATE "LINKER:--enable-new-dtags")
    endforeach()
    get_property(children DIRECTORY "${directory}" PROPERTY SUBDIRECTORIES)
    foreach(child IN LISTS children)
        kons_relocate_directory("${child}")
    endforeach()
endfunction()

# Upstream Fcitx5CompilerSettings unconditionally restores its absolute prefix
# RPATH. Defer the final target properties until all upstream directories have
# been configured rather than patching installed ELF bytes or requiring patchelf.
cmake_language(DEFER DIRECTORY "${CMAKE_SOURCE_DIR}" CALL kons_relocate_directory "${CMAKE_SOURCE_DIR}")
