/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 * Modified for Kons, 2026-11-14: directly extracted from app/src/main/cpp/native-lib.cpp
 * at eb5b50216e70484a009933d9519db76005f1faf3. Original IM/config/status
 * operations retained; desktop lifecycle, native validation and save errors added.
 */
#include "FcitxController.h"
#include <algorithm>
#include <stdexcept>
#include <unordered_set>

FcitxController::~FcitxController() {
    // Instance finalizes (deletes) all remaining ICs before unloading addons.
    // Release our owning registry first, while engines and callbacks still live.
    if (p_instance) {
        if (auto *frontend = p_instance->addonManager().addon("androidfrontend", false)) {
            frontend->call<fcitx::IAndroidFrontend::clearInputContexts>();
        }
    }
}

bool FcitxController::allowedAddon(std::string_view addon) {
    return !addon.empty() && std::find(KonsAllowedAddons.begin(), KonsAllowedAddons.end(), addon) != KonsAllowedAddons.end();
}

bool FcitxController::sendKey(const fcitx::Key &key, bool up, int timestamp) {
    return p_frontend->call<fcitx::IAndroidFrontend::keyEvent>(key, up, timestamp);
}

std::vector<const fcitx::InputMethodEntry *> FcitxController::listInputMethods() {
    const auto &imMgr = p_instance->inputMethodManager();
    const auto &list = imMgr.currentGroup().inputMethodList();
    std::vector<const fcitx::InputMethodEntry *> entries;
    entries.reserve(list.size());
    for (const auto &ime : list) {
        const auto *entry = imMgr.entry(ime.name());
        if (!entry) throw fcitx::ConfigValidationError("Profile references an unavailable input method");
        entries.emplace_back(entry);
    }
    return entries;
}

std::unique_ptr<InputMethodStatus> FcitxController::inputMethodStatus() {
    auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
    if (!ic) return nullptr;
    auto *entry = p_instance->inputMethodEntry(ic);
    auto *engine = p_instance->inputMethodEngine(ic);
    if (!entry || !engine) return nullptr;
    return std::make_unique<InputMethodStatus>(entry, engine, ic);
}

void FcitxController::setInputMethod(const std::string &ime) {
    const auto &entries = p_instance->inputMethodManager().currentGroup().inputMethodList();
    if (std::none_of(entries.begin(), entries.end(), [&ime](const auto &entry) { return entry.name() == ime; }))
        throw fcitx::ConfigValidationError("Input method is not enabled");
    p_frontend->call<fcitx::IAndroidFrontend::resetInputContext>();
    auto &manager = p_instance->inputMethodManager();
    currentInputMethod_ = ime;
    // Fcitx's group default intentionally excludes the first (keyboard) item.
    // Keep the actual choice in the private profile rather than creating a dummy IC.
    manager.setKonsCurrentInputMethod(ime);
    manager.setDefaultInputMethod(ime);
    applyCurrentInputMethod();
    manager.save();
}

void FcitxController::applyCurrentInputMethod() {
    if (auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>())
        p_instance->setCurrentInputMethod(ic, currentInputMethod_, true);
}

std::vector<const fcitx::InputMethodEntry *> FcitxController::availableInputMethods() {
    std::vector<const fcitx::InputMethodEntry *> entries;
    p_instance->inputMethodManager().foreachEntries([&](const auto &entry) {
        if (allowedAddon(entry.addon())) entries.emplace_back(&entry);
        return true;
    });
    std::sort(entries.begin(), entries.end(), [](auto left, auto right) { return left->uniqueName() < right->uniqueName(); });
    return entries;
}

void FcitxController::setEnabledInputMethods(const std::vector<std::string> &entries) {
    if (entries.empty()) throw fcitx::ConfigValidationError("Enabled group may not be empty");
    std::unordered_set<std::string> seen;
    auto &imMgr = p_instance->inputMethodManager();
    for (const auto &name : entries) {
        const auto *entry = imMgr.entry(name);
        if (!entry || !allowedAddon(entry->addon()) || !seen.insert(name).second)
            throw fcitx::ConfigValidationError("Enabled list contains an unavailable or duplicate input method");
    }
    // Copy the original group: preserve layouts and all still-present items.
    p_frontend->call<fcitx::IAndroidFrontend::resetInputContext>();
    auto newGroup = imMgr.currentGroup();
    const auto &oldItems = imMgr.currentGroup().inputMethodList();
    auto &list = newGroup.inputMethodList();
    list.clear();
    for (const auto &name : entries) {
        const auto found = std::find_if(oldItems.begin(), oldItems.end(), [&name](const auto &item) { return item.name() == name; });
        if (found != oldItems.end()) list.push_back(*found);
        else list.emplace_back(name);
    }
    const auto oldDefault = newGroup.defaultInputMethod();
    newGroup.setDefaultInputMethod(oldDefault);
    if (!seen.contains(currentInputMethod_)) currentInputMethod_ = entries.front();
    imMgr.setGroup(std::move(newGroup));
    imMgr.setKonsCurrentInputMethod(currentInputMethod_);
    applyCurrentInputMethod();
    imMgr.save();
}

fcitx::RawConfig FcitxController::mergeConfigDesc(const fcitx::Configuration &conf) {
    fcitx::RawConfig topLevel;
    conf.save(*topLevel.get("cfg", true));
    conf.dumpDescription(*topLevel.get("desc", true));
    return topLevel;
}

const fcitx::Configuration &FcitxController::configuration(const std::string &scope, const std::string &name, const std::string &path) {
    const fcitx::Configuration *result = nullptr;
    if (scope == "global") result = globalConfigView_.get();
    else if (scope == "addon" || scope == "subconfig") {
        auto addon = getAddonInstance(name);
        if (addon) result = scope == "addon" ? addon->getConfig() : addon->getSubConfig(path);
    } else if (scope == "input-method") {
        const auto entry = p_instance->inputMethodManager().entry(name);
        if (entry && entry->isConfigurable() && allowedAddon(entry->addon())) {
            if (const auto engine = p_instance->inputMethodEngine(name)) result = engine->getConfigForInputMethod(*entry);
        }
    }
    if (!result) throw fcitx::ConfigValidationError("Configuration scope is unavailable or not configurable");
    return *result;
}

std::unique_ptr<fcitx::RawConfig> FcitxController::getGlobalConfig() {
    return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(configuration("global", "", "")));
}
void FcitxController::setGlobalConfig(const fcitx::RawConfig &config) {
    configuration("global", "", "").validate(config, true);
    // Load against the original configuration, not the runtime-only hotkey override.
    fcitx::RawConfig original;
    globalConfigView_->save(original);
    p_instance->globalConfig().load(original);
    p_instance->globalConfig().load(config, true);
    globalConfigView_ = p_instance->globalConfig().config().clone();
    if (p_instance->globalConfig().safeSave()) p_instance->reloadConfig();
    disableGlobalHotkeys();
}
fcitx::AddonInstance *FcitxController::getAddonInstance(const std::string &addon) {
    if (!allowedAddon(addon)) return nullptr;
    const auto info = p_instance->addonManager().addonInfo(addon);
    if (!info || !info->isConfigurable()) return nullptr;
    return p_instance->addonManager().addon(addon, true);
}
std::unique_ptr<fcitx::RawConfig> FcitxController::getAddonConfig(const std::string &name) {
    return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(configuration("addon", name, "")));
}
void FcitxController::setAddonConfig(const std::string &name, const fcitx::RawConfig &config) {
    configuration("addon", name, "").validate(config, true);
    getAddonInstance(name)->setConfig(config);
}
std::unique_ptr<fcitx::RawConfig> FcitxController::getAddonSubConfig(const std::string &name, const std::string &path) {
    return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(configuration("subconfig", name, path)));
}
void FcitxController::setAddonSubConfig(const std::string &name, const std::string &path, const fcitx::RawConfig &config) {
    configuration("subconfig", name, path).validate(config, true);
    getAddonInstance(name)->setSubConfig(path, config);
}
std::unique_ptr<fcitx::RawConfig> FcitxController::getInputMethodConfig(const std::string &name) {
    return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(configuration("input-method", name, "")));
}
void FcitxController::setInputMethodConfig(const std::string &name, const fcitx::RawConfig &config) {
    configuration("input-method", name, "").validate(config, true);
    const auto entry = p_instance->inputMethodManager().entry(name);
    p_instance->inputMethodEngine(name)->setConfigForInputMethod(*entry, config);
}

std::vector<AddonStatus> FcitxController::getAddons() {
    auto &manager = p_instance->addonManager();
    std::vector<AddonStatus> addons;
    for (const auto name : KonsAllowedAddons) {
        if (name.empty()) continue;
        const auto info = manager.addonInfo(std::string(name));
        if (info) addons.emplace_back(info, manager.addon(std::string(name), false) != nullptr);
    }
    return addons;
}

std::vector<ActionEntity> FcitxController::statusAreaActions() {
    std::vector<ActionEntity> actions;
    auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
    if (!ic) return actions;
    for (auto group : {fcitx::StatusGroup::BeforeInputMethod, fcitx::StatusGroup::InputMethod, fcitx::StatusGroup::AfterInputMethod}) {
        for (auto action : ic->statusArea().actions(group)) actions.emplace_back(action, ic);
    }
    return actions;
}

bool FcitxController::activateAction(int id) {
    auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
    if (!ic) return false;
    const auto actions = statusAreaActions();
    const auto contains = [&](const auto &self, const std::vector<ActionEntity> &items) -> bool {
        for (const auto &item : items) {
            if (item.id == id && !item.isSeparator) return true;
            if (item.menu && self(self, *item.menu)) return true;
        }
        return false;
    };
    if (!contains(contains, actions)) return false;
    const auto action = p_instance->userInterfaceManager().lookupActionById(id);
    if (!action) return false;
    action->activate(ic);
    return true;
}

void FcitxController::disableGlobalHotkeys() {
    fcitx::RawConfig override;
    for (const auto name : {"TriggerKeys", "AltTriggerKeys", "ActivateKeys", "DeactivateKeys", "EnumerateForwardKeys", "EnumerateBackwardKeys", "EnumerateGroupForwardKeys", "EnumerateGroupBackwardKeys"})
        override.get(std::string("Hotkey/") + name, true);
    p_instance->globalConfig().load(override, true);
}
void FcitxController::save() { p_instance->save(); }

void FcitxController::startup(int argc, char **argv, const std::function<void(fcitx::AddonInstance *)> &setupCallback) {
    p_instance = std::make_unique<fcitx::Instance>(argc, argv);
    p_instance->addonManager().registerDefaultLoader(nullptr);
    p_instance->initialize();
    p_frontend = p_instance->addonManager().addon("androidfrontend");
    if (!p_frontend) throw std::runtime_error("Private frontend is unavailable");
    globalConfigView_ = p_instance->globalConfig().config().clone();
    disableGlobalHotkeys();
    const auto selected = p_instance->inputMethodManager().konsCurrentInputMethod();
    if (!selected.empty()) currentInputMethod_ = selected;
    const auto &enabled = p_instance->inputMethodManager().currentGroup().inputMethodList();
    if (enabled.empty()) throw fcitx::ConfigValidationError("Enabled input-method group is empty");
    if (std::none_of(enabled.begin(), enabled.end(), [this](const auto &entry) { return entry.name() == currentInputMethod_; })) {
        if (!selected.empty()) throw fcitx::ConfigValidationError("Persisted current input method is not enabled");
        currentInputMethod_ = enabled.front().name();
    }
    if (selected.empty()) p_instance->inputMethodManager().setKonsCurrentInputMethod(currentInputMethod_);
    setupCallback(p_frontend);
}
void FcitxController::exit(int code) { p_instance->exit(code); }
