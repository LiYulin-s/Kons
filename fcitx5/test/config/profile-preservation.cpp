// SPDX-License-Identifier: GPL-3.0-or-later
// Uses the staged, pinned Fcitx addons. Each scenario is a fresh process because
// StandardPaths is a singleton. No host daemon/configuration is consulted.

#include <unistd.h>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <iterator>
#include <memory>
#include <sstream>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>
#include <fcitx-config/configuration.h>
#include <fcitx-config/iniparser.h>
#include <fcitx-config/rawconfig.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputmethodgroup.h>
#include <fcitx/inputmethodmanager.h>
#include <fcitx/instance.h>

namespace disk = std::filesystem;

void require(bool condition, const char *message) {
    if (!condition) {
        throw std::runtime_error(message);
    }
}

void environment(const char *name, const disk::path &value) {
    require(setenv(name, value.c_str(), 1) == 0, "cannot set private native environment");
}

std::string bytes(const disk::path &path) {
    std::ifstream input(path, std::ios::binary);
    require(input.is_open(), "cannot open native profile fixture");
    return std::string(std::istreambuf_iterator<char>(input), {});
}

void writeBytes(const disk::path &path, const std::string &value) {
    std::ofstream output(path, std::ios::binary);
    output << value;
    output.flush();
    require(static_cast<bool>(output), "cannot write native profile fixture");
}

fcitx::RawConfig readProfile(const disk::path &path) {
    std::ifstream input(path, std::ios::binary);
    fcitx::RawConfig result;
    require(fcitx::readFromIniChecked(result, input), "persisted profile is not strict INI");
    return result;
}

void expectValue(const fcitx::RawConfig &raw, const char *path, const char *value) {
    const auto *actual = raw.valueByPath(path);
    require(actual && *actual == value, path);
}

struct WriteObserver {
    size_t successes = 0;
    size_t failures = 0;
    bool invalidPath = false;

    static void observe(void *data, const disk::path &path, bool success) noexcept {
        auto &self = *static_cast<WriteObserver *>(data);
        self.invalidPath |= !path.is_absolute();
        if (success) {
            self.successes++;
        } else {
            self.failures++;
            fcitx::setConfigWritesEnabled(false);
        }
    }
};

class PrivateRuntime {
public:
    explicit PrivateRuntime(const disk::path &runtime) {
        require(disk::is_directory(runtime / "lib/fcitx5"), "staged addons are missing");
        require(disk::is_regular_file(runtime / "share/fcitx5/inputmethod/pinyin.conf"),
                "staged pinyin profile is missing");
        char pattern[] = "/tmp/kons-profile-regression-XXXXXX";
        const auto *created = mkdtemp(pattern);
        require(created, "cannot create private native test root");
        root = created;
        profile = root / "config/fcitx5/profile";
        disk::create_directories(profile.parent_path());
        disk::create_directories(root / "data/fcitx5");
        disk::create_directories(root / "cache");
        disk::create_directories(root / "runtime");
        for (const auto &directory : {root, root / "config", profile.parent_path(),
                                      root / "data", root / "data/fcitx5",
                                      root / "cache", root / "runtime"}) {
            disk::permissions(directory, disk::perms::owner_all);
        }
        environment("HOME", root);
        environment("XDG_CONFIG_HOME", root / "config");
        environment("FCITX_CONFIG_HOME", root / "config/fcitx5");
        environment("XDG_DATA_HOME", root / "data");
        environment("FCITX_DATA_HOME", root / "data/fcitx5");
        environment("XDG_CACHE_HOME", root / "cache");
        environment("XDG_RUNTIME_DIR", root / "runtime");
        environment("XDG_DATA_DIRS", runtime / "share");
        environment("FCITX_DATA_DIRS", runtime / "share/fcitx5");
        environment("FCITX_ADDON_DIRS", runtime / "lib/fcitx5");
        environment("LIBIME_MODEL_DIRS", runtime / "lib/libime");
        environment("XDG_CONFIG_DIRS", "");
        environment("FCITX_CONFIG_DIRS", "");
        environment("SKIP_FCITX_PATH", "1");
        environment("SKIP_FCITX_SYSTEM_PATH", "0");
        environment("SKIP_FCITX_USER_PATH", "0");
        fcitx::setConfigSaveObserver(&WriteObserver::observe, &writes);
        fcitx::setConfigWritesEnabled(true);
    }

    ~PrivateRuntime() {
        fcitx::setConfigWritesEnabled(false);
        fcitx::setConfigSaveObserver(nullptr, nullptr);
        std::error_code ignored;
        disk::permissions(profile.parent_path(), disk::perms::owner_all, ignored);
        disk::remove_all(root, ignored);
    }

    disk::path root;
    disk::path profile;
    WriteObserver writes;
};

const std::string validProfile =
    "[Extension]\nValue=keep-root\n"
    "[Groups/0]\nName=Alpha\nDefault Layout=us\nDefaultIM=pinyin\nMarker=group-alpha\n"
    "[Groups/0/Items/0]\nName=keyboard-us\nLayout=\nMarker=alpha-keyboard\n"
    "[Groups/0/Items/1]\nName=pinyin\nLayout=\nMarker=alpha-pinyin\n"
    "[Groups/1]\nName=Beta\nDefault Layout=us\nDefaultIM=pinyin\nMarker=group-beta\n"
    "[Groups/1/Items/0]\nName=keyboard-us\nLayout=\nMarker=beta-keyboard\n"
    "[Groups/1/Items/1]\nName=pinyin\nLayout=\nMarker=beta-pinyin\n"
    "[GroupOrder]\n0=Alpha\n1=Beta\n"
    "[Kons]\nCurrentInputMethod=keyboard-us\nFuture=keep-selection-extension\n";

void initialize(std::unique_ptr<fcitx::Instance> &instance) {
    // Matches the helper's loader closure; no system-daemon or test engine.
    char program[] = "kons-profile-regression";
    char disable[] = "--disable=all";
    char enable[] = "--enable=androidfrontend,androidkeyboard,pinyin,table,punctuation,pinyinhelper,fullwidth,spell,quickphrase,unicode,clipboard,chttrans";
    char *arguments[] = {program, disable, enable, nullptr};
    instance = std::make_unique<fcitx::Instance>(3, arguments);
    instance->addonManager().registerDefaultLoader(nullptr);
    instance->initialize();
}

void checkReorderedProfile(PrivateRuntime &runtime, fcitx::InputMethodManager &manager) {
    require(manager.konsCurrentInputMethod() == "keyboard-us",
            "persisted actual keyboard selection was coerced to DefaultIM");
    manager.setCurrentGroup("Beta");
    auto reordered = *manager.group("Beta");
    auto &items = reordered.inputMethodList();
    require(items.size() == 2, "real group did not load both installed entries");
    std::swap(items[0], items[1]);
    manager.setGroup(std::move(reordered));
    manager.setKonsCurrentInputMethod("keyboard-us");
    const auto before = runtime.writes.successes;
    manager.save();
    require(runtime.writes.successes == before + 1 && runtime.writes.failures == 0,
            "profile save was not an observed real write");
    auto persisted = readProfile(runtime.profile);
    expectValue(persisted, "Groups/0/Name", "Beta");
    expectValue(persisted, "Groups/0/Marker", "group-beta");
    expectValue(persisted, "Groups/0/Items/0/Name", "pinyin");
    expectValue(persisted, "Groups/0/Items/0/Marker", "beta-pinyin");
    expectValue(persisted, "Groups/0/Items/1/Marker", "beta-keyboard");
    expectValue(persisted, "Groups/1/Name", "Alpha");
    expectValue(persisted, "Groups/1/Marker", "group-alpha");
    expectValue(persisted, "Groups/1/Items/0/Marker", "alpha-keyboard");
    expectValue(persisted, "Extension/Value", "keep-root");
    expectValue(persisted, "Kons/CurrentInputMethod", "keyboard-us");
    expectValue(persisted, "Kons/Future", "keep-selection-extension");
    manager.save();
    manager.load();
    require(manager.groups() == std::vector<std::string>{"Beta", "Alpha"},
            "saved group order did not survive real reload");
    require(manager.konsCurrentInputMethod() == "keyboard-us", "actual selection did not survive reload");
    expectValue(readProfile(runtime.profile), "Groups/0/Items/0/Marker", "beta-pinyin");
    auto shortened = *manager.group("Beta");
    shortened.inputMethodList().erase(shortened.inputMethodList().begin());
    manager.setGroup(std::move(shortened));
    manager.setKonsCurrentInputMethod("keyboard-us");
    manager.save();
    persisted = readProfile(runtime.profile);
    expectValue(persisted, "Groups/0/Items/0/Name", "keyboard-us");
    expectValue(persisted, "Groups/0/Items/0/Marker", "beta-keyboard");
    require(!persisted.get("Groups/0/Items/1"), "removed profile item was resurrected");
}

int run(const disk::path &prefix, const std::string &scenario) {
    PrivateRuntime runtime(prefix);
    const bool invalid = scenario.starts_with("invalid-");
    if (scenario == "invalid-empty") {
        writeBytes(runtime.profile, "# Existing but empty must not become a default profile.\n");
    } else if (scenario == "invalid-layout") {
        writeBytes(runtime.profile, "[Groups/0]\nName=Broken\n[Groups/0/Items/0]\nName=keyboard-us\n");
    } else if (scenario == "invalid-input-method") {
        writeBytes(runtime.profile, "[Groups/0]\nName=Broken\nDefault Layout=us\n[Groups/0/Items/0]\nName=not-installed\n");
    } else if (scenario == "invalid-syntax") {
        writeBytes(runtime.profile, validProfile + "[Bad]\nnot-an-assignment\n");
    } else if (scenario == "invalid-dangling-symlink") {
        disk::create_symlink("must-not-create", runtime.profile);
    } else if (scenario == "invalid-directory") {
        disk::create_directory(runtime.profile);
    } else if (scenario != "missing") {
        writeBytes(runtime.profile, validProfile);
    }
    const auto original = disk::is_regular_file(runtime.profile) ? bytes(runtime.profile) : std::string();
    if (scenario == "invalid-permissions") {
        require(geteuid() != 0, "unreadable-profile regression must run unprivileged");
        disk::permissions(runtime.profile, disk::perms::none);
    }
    const auto addonConfig = runtime.profile.parent_path() / "conf/androidkeyboard.conf";
    if (scenario == "invalid-addon-constraint") {
        disk::create_directory(addonConfig.parent_path());
        writeBytes(addonConfig, "EnableWordHint=not-a-boolean\n");
    }
    std::unique_ptr<fcitx::Instance> instance;
    bool rejected = false;
    try {
        initialize(instance);
    } catch (const fcitx::ConfigValidationError &) {
        rejected = true;
        fcitx::setConfigWritesEnabled(false);
    }
    if (invalid) {
        require(rejected, "existing invalid profile was silently replaced by defaults");
        instance.reset();
        if (scenario == "invalid-permissions") {
            disk::permissions(runtime.profile, disk::perms::owner_read | disk::perms::owner_write);
        }
        if (scenario == "invalid-addon-constraint") {
            require(bytes(addonConfig) == "EnableWordHint=not-a-boolean\n",
                    "addon constructor failure rewrote invalid known option");
        }
        if (scenario == "invalid-dangling-symlink") {
            require(disk::is_symlink(runtime.profile), "dangling profile symlink was replaced");
            require(!disk::exists(runtime.profile.parent_path() / "must-not-create"),
                    "default save created the dangling profile target");
        } else if (scenario == "invalid-directory") {
            require(disk::is_directory(runtime.profile), "unreadable profile directory was replaced");
        } else {
            require(bytes(runtime.profile) == original, "invalid profile disk bytes changed");
        }
        return 0;
    }
    require(!rejected && instance, "real staged runtime failed to initialize");
    auto &manager = instance->inputMethodManager();
    if (scenario == "missing") {
        require(manager.groupCount() > 0, "ENOENT did not use the real default-group path");
        require(!disk::exists(runtime.profile), "loading a missing profile unexpectedly wrote it");
        manager.save();
        require(disk::is_regular_file(runtime.profile), "explicit first-run save did not persist profile");
    } else if (scenario == "roundtrip") {
        checkReorderedProfile(runtime, manager);
    } else if (scenario == "reload-rollback") {
        const auto groups = manager.groups();
        const auto current = manager.konsCurrentInputMethod();
        const std::string broken = "[Groups/0]\nName=Invalid\n";
        writeBytes(runtime.profile, broken);
        bool failed = false;
        try {
            manager.load();
        } catch (const fcitx::ConfigValidationError &) {
            failed = true;
        }
        require(failed, "invalid reload was accepted");
        require(manager.groups() == groups && manager.konsCurrentInputMethod() == current,
                "failed reload changed in-memory groups or selection");
        fcitx::setConfigWritesEnabled(false);
        instance.reset();
        require(bytes(runtime.profile) == broken, "failed reload/destruction rewrote broken bytes");
    } else if (scenario == "save-failure") {
        require(geteuid() != 0, "save-failure regression must run unprivileged (no permission bypass)");
        manager.setCurrentGroup("Beta");
        manager.setKonsCurrentInputMethod("pinyin");
        disk::permissions(runtime.profile.parent_path(), disk::perms::owner_read | disk::perms::owner_exec);
        const auto failures = runtime.writes.failures;
        manager.save();
        require(runtime.writes.failures == failures + 1, "unwritable native save was not reported false");
        require(bytes(runtime.profile) == original, "failed native save changed disk bytes");
        disk::permissions(runtime.profile.parent_path(), disk::perms::owner_all);
        manager.save();
        require(bytes(runtime.profile) == original, "fault-latched native save ran after permissions recovered");
        instance.reset();
        require(bytes(runtime.profile) == original, "destruction retried a latched failed save");
    } else {
        throw std::runtime_error("unknown native profile regression scenario");
    }
    fcitx::setConfigWritesEnabled(false);
    instance.reset();
    require(!runtime.writes.invalidPath, "native observer returned an unresolved destination");
    return 0;
}

int main(int argc, char **argv) {
    if (argc != 3) {
        std::cerr << "usage: kons-fcitx-profile-regression <staged-prefix> <scenario>\n";
        return 1;
    }
    try {
        return run(disk::canonical(argv[1]), argv[2]);
    } catch (const std::exception &error) {
        fcitx::setConfigWritesEnabled(false);
        fcitx::setConfigSaveObserver(nullptr, nullptr);
        std::cerr << error.what() << '\n';
        return 1;
    }
}
