/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 * Modified for Kons, 2026-11-14: directly extracted from app/src/main/cpp/native-lib.cpp
 * at eb5b50216e70484a009933d9519db76005f1faf3. JNI/Android pumping removed;
 * private desktop lifecycle, validated configuration and real action IDs added.
 */
#pragma once
#include <array>
#include <functional>
#include <memory>
#include <string_view>
#include <fcitx/instance.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputmethodentry.h>
#include <fcitx/inputmethodengine.h>
#include <fcitx/inputmethodmanager.h>
#include <fcitx/userinterfacemanager.h>
#include <fcitx/action.h>
#include <fcitx/statusarea.h>
#include <fcitx-config/iniparser.h>
#include "vendor/fcitx5-android/app/src/main/cpp/androidfrontend/androidfrontend_public.h"

inline constexpr std::array<std::string_view, 12> KonsAllowedAddons = {
    "androidfrontend", "androidkeyboard", "pinyin", "table", "punctuation", "pinyinhelper",
    "fullwidth", "spell", "quickphrase", "unicode", "clipboard", "chttrans"};

class FcitxController {
public:
    ~FcitxController();
    void startup(int argc, char **argv, const std::function<void(fcitx::AddonInstance *)> &setupCallback);
    fcitx::Instance &instance() { return *p_instance; }
    fcitx::AddonInstance &frontend() { return *p_frontend; }
    void exit(int code = 0);
    bool sendKey(const fcitx::Key &key, bool up, int timestamp);
    std::vector<const fcitx::InputMethodEntry *> listInputMethods();
    std::unique_ptr<InputMethodStatus> inputMethodStatus();
    const std::string &currentInputMethod() const { return currentInputMethod_; }
    void setInputMethod(const std::string &ime);
    void applyCurrentInputMethod();
    std::vector<const fcitx::InputMethodEntry *> availableInputMethods();
    void setEnabledInputMethods(const std::vector<std::string> &entries);
    static bool allowedAddon(std::string_view addon);
    static fcitx::RawConfig mergeConfigDesc(const fcitx::Configuration &conf);
    const fcitx::Configuration &configuration(const std::string &scope, const std::string &name, const std::string &path);
    std::unique_ptr<fcitx::RawConfig> getGlobalConfig();
    void setGlobalConfig(const fcitx::RawConfig &config);
    fcitx::AddonInstance *getAddonInstance(const std::string &addon);
    std::unique_ptr<fcitx::RawConfig> getAddonConfig(const std::string &addonName);
    void setAddonConfig(const std::string &addonName, const fcitx::RawConfig &config);
    std::unique_ptr<fcitx::RawConfig> getAddonSubConfig(const std::string &addonName, const std::string &path);
    void setAddonSubConfig(const std::string &addonName, const std::string &path, const fcitx::RawConfig &config);
    std::unique_ptr<fcitx::RawConfig> getInputMethodConfig(const std::string &imName);
    void setInputMethodConfig(const std::string &imName, const fcitx::RawConfig &config);
    std::vector<AddonStatus> getAddons();
    std::vector<ActionEntity> statusAreaActions();
    bool activateAction(int id);
    void save();
    void disableGlobalHotkeys();
private:
    std::unique_ptr<fcitx::Instance> p_instance;
    fcitx::AddonInstance *p_frontend = nullptr;
    std::unique_ptr<fcitx::Configuration> globalConfigView_;
    std::string currentInputMethod_ = "keyboard-us";
};
