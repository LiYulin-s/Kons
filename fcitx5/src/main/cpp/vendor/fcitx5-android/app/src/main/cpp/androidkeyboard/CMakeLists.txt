# SPDX-License-Identifier: LGPL-2.1-or-later
# SPDX-FileCopyrightText: Fcitx5 for Android Contributors
# Modified for Kons, 2026-11-14: install the shared addon and use the retained PO catalogs.
add_definitions(-DFCITX_GETTEXT_DOMAIN=\"fcitx5-android\")

add_library(androidkeyboard MODULE androidkeyboard.cpp)
target_link_libraries(androidkeyboard Fcitx5::Core Fcitx5::Utils Fcitx5::Module::Spell)
set_target_properties(androidkeyboard PROPERTIES
        INSTALL_RPATH "$ORIGIN/.." INSTALL_RPATH_USE_LINK_PATH FALSE)
install(TARGETS androidkeyboard LIBRARY DESTINATION "${CMAKE_INSTALL_LIBDIR}/fcitx5")

configure_file(androidkeyboard.conf.in.in androidkeyboard.conf.in @ONLY)
fcitx5_translate_desktop_file(${CMAKE_CURRENT_BINARY_DIR}/androidkeyboard.conf.in androidkeyboard.conf
        PO_DIRECTORY "${KONS_ANDROID_PO_DIR}")
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/androidkeyboard.conf"
        DESTINATION "${FCITX_INSTALL_PKGDATADIR}/addon"
        COMPONENT config)