// SPDX-License-Identifier: GPL-3.0-or-later
// Exercises the private Fcitx patch, not a reimplementation of its parser/model.

#include <fcntl.h>
#include <unistd.h>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <iterator>
#include <optional>
#include <sstream>
#include <stdexcept>
#include <streambuf>
#include <string>
#include <thread>
#include <utility>
#include <vector>
#include <fcitx-config/configuration.h>
#include <fcitx-config/iniparser.h>
#include <fcitx-config/rawconfig.h>
#include <fcitx-utils/fdstreambuf.h>
#include <fcitx-utils/fs.h>
#include <fcitx-utils/standardpaths.h>
#include <fcitx-utils/unixfd.h>

namespace fs = std::filesystem;
using fcitx::Configuration;
using fcitx::ConfigValidationError;
using fcitx::IFDStreamBuf;
using fcitx::IntConstrain;
using fcitx::Option;
using fcitx::RawConfig;
using fcitx::StandardPaths;
using fcitx::StandardPathsType;
using fcitx::readFromIni;
using fcitx::readFromIniChecked;
using fcitx::safeSaveAsIni;
using fcitx::safeSaveConfig;
using fcitx::setConfigSaveObserver;
using fcitx::setConfigWritesEnabled;
using fcitx::writeAsIni;

FCITX_CONFIGURATION(
    ChildConfig,
    Option<int, IntConstrain> count{this, "Count", "Count", 2, IntConstrain(1, 9)};
    Option<std::vector<std::string>> words{this, "Words", "Words"};)

FCITX_CONFIGURATION(
    PreservationConfig,
    Option<int, IntConstrain> number{this, "Number", "Number", 3, IntConstrain(1, 9)};
    Option<ChildConfig> child{this, "Child", "Child"};
    Option<std::vector<ChildConfig>> children{this, "Children", "Children"};
    Option<std::vector<std::string>> sequence{this, "Sequence", "Sequence"};
    Option<std::optional<std::string>> optional{this, "Optional", "Optional"};)

void require(bool condition, const char *message) {
    if (!condition) {
        throw std::runtime_error(message);
    }
}

std::string ini(const RawConfig &config) {
    std::ostringstream stream;
    require(writeAsIni(config, stream), "INI serialization failed");
    return stream.str();
}

RawConfig saved(const Configuration &config) {
    RawConfig result;
    config.save(result);
    return result;
}

RawConfig parsed(const std::string &text) {
    RawConfig result;
    std::istringstream stream(text);
    require(readFromIniChecked(result, stream), "valid regression fixture was rejected");
    return result;
}

void expectValue(const RawConfig &raw, const char *path, const char *value) {
    const auto *actual = raw.valueByPath(path);
    require(actual && *actual == value, path);
}

template <typename Operation>
void invalidConfig(Operation operation) {
    bool rejected = false;
    try {
        operation();
    } catch (const ConfigValidationError &) {
        rejected = true;
    }
    require(rejected, "invalid configuration did not raise ConfigValidationError");
}

void testTransactionalLoadAndPreservation() {
    auto original = parsed(
        "Number=4\n"
        "[Extension/Deep]\nValue=keep-root\n"
        "[Child]\nCount=5\nFuture=keep-child\n"
        "[Child/Words]\n0=one\n1=two\nMetadata=keep-list\n"
        "[Children/0]\nCount=6\nIdentity=first\n"
        "[Children/1]\nCount=7\nIdentity=second\n"
        "[Children]\nMetadata=keep-custom-list\n"
        "[Sequence]\n0=a\n1=b\n2=c\nMetadata=keep-sequence\n"
        "[Optional]\nMetadata=keep-optional\nValue=present\n"
        "[Optional/Value]\nFuture=keep-value-child\n");
    original["Extension/Deep/Value"].setComment("unregistered comment");
    PreservationConfig config;
    config.load(original);
    const auto before = ini(saved(config));
    expectValue(saved(config), "Child/Future", "keep-child");
    expectValue(saved(config), "Optional/Value/Future", "keep-value-child");
    require(saved(config).get("Extension/Deep/Value")->comment() ==
                "unregistered comment", "unknown RawConfig comment was lost");

    auto valid = parsed("Number=8\n[Child]\nCount=4\n");
    config.validate(valid, true);
    require(ini(saved(config)) == before, "validate changed live state");
    auto invalid = parsed(
        "Number=8\n[Child]\nCount=99\nFuture=must-not-replace\n"
        "[Extension/Deep]\nValue=must-not-replace\n");
    invalidConfig([&] { config.load(invalid, true); });
    require(ini(saved(config)) == before,
            "failed partial load changed a preceding known option or unknown tree");
    invalidConfig([&] { config.load(invalid, false); });
    require(ini(saved(config)) == before, "failed full load changed state");

    config.load(valid, true);
    auto result = saved(config);
    expectValue(result, "Number", "8");
    expectValue(result, "Child/Count", "4");
    expectValue(result, "Child/Future", "keep-child");
    expectValue(result, "Extension/Deep/Value", "keep-root");
    auto copy = config.clone();
    require(ini(saved(*copy)) == ini(result), "typed clone lost preserved data");
    PreservationConfig assigned;
    assigned = config;
    require(ini(saved(assigned)) == ini(result), "copyHelper lost preserved data");

    config.sequence.setValue(std::vector<std::string>{"c", "a"});
    auto children = config.children.value();
    std::swap(children[0], children[1]);
    children.pop_back();
    config.children.setValue(std::move(children));
    result = saved(config);
    expectValue(result, "Sequence/0", "c");
    expectValue(result, "Sequence/1", "a");
    require(!result.get("Sequence/2"), "deleted list tail reappeared");
    expectValue(result, "Sequence/Metadata", "keep-sequence");
    expectValue(result, "Children/0/Identity", "second");
    require(!result.get("Children/1"), "deleted custom list member reappeared");
    expectValue(result, "Children/Metadata", "keep-custom-list");

    config.load(parsed("[Sequence]\n0=only\n[Child/Words]\n0=replaced\n"), true);
    result = saved(config);
    require(!result.get("Sequence/1"), "partial list replacement retained old numeric members");
    require(!result.get("Child/Words/1"), "nested partial list retained old numeric members");
    expectValue(result, "Child/Words/Metadata", "keep-list");
    config.load(parsed("[Sequence]\nMetadata=keep-sequence\n"), true);
    require(!saved(config).get("Sequence/0"), "explicit empty list was not saved");
    config.optional.setValue(std::nullopt);
    result = saved(config);
    require(!result.get("Optional/Value"), "cleared Optional Value reappeared");
    expectValue(result, "Optional/Metadata", "keep-optional");

    const auto stable = ini(result);
    invalidConfig([&] { config.load(parsed("[Sequence]\n0=a\n2=hole\n"), true); });
    require(ini(saved(config)) == stable, "noncontiguous list changed live state");
    config.load(parsed("Number=5\n"), false);
    result = saved(config);
    require(!result.get("Extension"), "full load did not replace the original tree");
    require(config.child->count.value() == 2, "full load did not reset missing known values");
}

void testRuntimeDefaultsAndImplicitUnknowns() {
    PreservationConfig config;
    config.number.setValue(6);
    config.syncDefaultValueToCurrent();
    config.number.setValue(8);
    config.load(RawConfig(), false);
    require(config.number.value() == 6, "transaction copy lost runtime defaults");
    config.load(parsed("[Child]\nCount=2\nFuture=not-a-default\n"), true);
    auto roundTrip = parsed(ini(saved(config)));
    expectValue(roundTrip, "Child/Future", "not-a-default");
    config.load(parsed("[Optional]\nValue=original\n[Optional/Value]\nFuture=keep\n"), true);
    config.optional.setValue(std::string("new"));
    expectValue(parsed(ini(saved(config))), "Optional/Value/Future", "keep");
}

class FailingReadBuffer : public std::streambuf {
    int_type underflow() override {
        throw std::ios_base::failure("injected native stream read error");
    }
};

void testSharedStrictParser() {
    const std::vector<std::string> malformed{
        "Good=value\nnot-an-assignment\n",
        "Good=value\n[unterminated\n",
        "Good=value\n[malformed]suffix=bad\n",
        "Good=value\nBad=\"bad\\q\"\n",
        "Good=value\nBad=\"unterminated\n",
        "Good=value\n=value\n",
        "Good=value\n[Bad//Path]\nValue=bad\n",
        std::string("Good=value\nBad=x\0y\n", 19),
    };
    for (const auto &text : malformed) {
        auto target = parsed("Original=unchanged\n");
        const auto before = ini(target);
        std::istringstream input(text);
        require(!readFromIniChecked(target, input), "strict parser accepted malformed INI");
        require(ini(target) == before, "strict parser changed output on failure");
    }
    RawConfig permissive;
    std::istringstream oldInput("First=one\nignored bad line\nSecond=two\n");
    readFromIni(permissive, oldInput);
    expectValue(permissive, "First", "one");
    expectValue(permissive, "Second", "two");
    auto good = parsed("# comment\nName=\"quoted\\nvalue\"\n[Group/Sub]\nKey=x=y\n");
    expectValue(good, "Name", "quoted\nvalue");
    expectValue(good, "Group/Sub/Key", "x=y");
    FailingReadBuffer failingBuffer;
    std::istream badStream(&failingBuffer);
    RawConfig target;
    require(!readFromIniChecked(target, badStream), "stream read failure was accepted as EOF");
    IFDStreamBuf badFd(-1);
    std::istream nativeBadStream(&badFd);
    require(!readFromIniChecked(target, nativeBadStream), "native fd read error was accepted as EOF");
}

class PrivateDirectory {
public:
    PrivateDirectory() {
        char pattern[] = "/tmp/kons-config-regression-XXXXXX";
        const auto *created = mkdtemp(pattern);
        require(created, "cannot create private test directory");
        root = created;
        const auto config = (root / "config").string();
        const auto package = (root / "config/fcitx5").string();
        require(setenv("XDG_CONFIG_HOME", config.c_str(), 1) == 0, "setenv failed");
        require(setenv("FCITX_CONFIG_HOME", package.c_str(), 1) == 0, "setenv failed");
        require(setenv("XDG_CONFIG_DIRS", "", 1) == 0, "setenv failed");
        require(setenv("FCITX_CONFIG_DIRS", "", 1) == 0, "setenv failed");
        require(setenv("SKIP_FCITX_PATH", "1", 1) == 0, "setenv failed");
        require(setenv("SKIP_FCITX_SYSTEM_PATH", "0", 1) == 0, "setenv failed");
        require(setenv("SKIP_FCITX_USER_PATH", "0", 1) == 0, "setenv failed");
    }
    ~PrivateDirectory() {
        setConfigSaveObserver(nullptr, nullptr);
        setConfigWritesEnabled(false);
        std::error_code ignored;
        fs::remove_all(root, ignored);
    }
    fs::path root;
};

std::string fileBytes(const fs::path &path) {
    std::ifstream input(path, std::ios::binary);
    require(input.is_open(), "cannot read persisted file");
    return std::string(std::istreambuf_iterator<char>(input), {});
}

struct SaveRecord {
    fs::path path;
    bool result;
};

struct Saves {
    std::vector<SaveRecord> records;
    std::thread::id owner = std::this_thread::get_id();
    bool failedCapture = false;
    bool latchFailures = false;

    static void observe(void *data, const fs::path &path, bool result) noexcept {
        auto &self = *static_cast<Saves *>(data);
        if (!result && self.latchFailures) {
            setConfigWritesEnabled(false);
        }
        try {
            self.failedCapture |= std::this_thread::get_id() != self.owner;
            self.records.push_back({path, result});
        } catch (...) {
            self.failedCapture = true;
        }
    }
};

void testObservedAtomicSaves() {
    PrivateDirectory directory;
    Saves saves;
    setConfigSaveObserver(&Saves::observe, &saves);
    setConfigWritesEnabled(true);
    auto raw = parsed("Value=original\n[Unknown]\nNested=keep\n");
    require(safeSaveAsIni(raw, "regression.conf"), "initial real save failed");
    const auto path = directory.root / "config/fcitx5/regression.conf";
    require(saves.records.size() == 1 && saves.records.back().result,
            "successful save was not observed exactly once");
    require(saves.records.back().path == fs::weakly_canonical(path),
            "observer did not identify the actual persisted destination");
    const auto originalBytes = fileBytes(path);
    expectValue(parsed(originalBytes), "Unknown/Nested", "keep");

    setConfigWritesEnabled(false);
    raw["Value"] = "must-not-replace";
    require(!safeSaveAsIni(raw, "regression.conf"), "disabled write returned true");
    require(saves.records.size() == 2 && !saves.records.back().result,
            "gated save was not observed exactly once");
    require(fileBytes(path) == originalBytes, "write gate changed existing bytes");
    bool called = false;
    require(!safeSaveConfig(StandardPathsType::PkgConfig, "blocked/never.conf", [&](int) {
        called = true;
        return true;
    }), "gated custom write returned true");
    require(!called && !fs::exists(directory.root / "config/fcitx5/blocked"),
            "write gate invoked callback or created directories");
    setConfigWritesEnabled(true);

    require(!safeSaveConfig(StandardPathsType::PkgConfig, "regression.conf", [](int fd) {
        const char partial[] = "partial data";
        require(fcitx::fs::safeWrite(fd, partial, sizeof(partial) - 1) == sizeof(partial) - 1,
                "cannot write private temporary file");
        return false;
    }), "failed callback returned save success");
    require(fileBytes(path) == originalBytes, "failed callback replaced disk bytes");
    require(!safeSaveConfig(StandardPathsType::PkgConfig, "regression.conf", [](int) -> bool {
        throw std::runtime_error("failing save callback");
    }), "throwing callback returned save success");
    require(fileBytes(path) == originalBytes, "throwing callback replaced disk bytes");
    auto readOnly = StandardPaths::openPath(path, O_RDONLY);
    require(readOnly.isValid(), "cannot open read-only fd");
    require(!writeAsIni(raw, readOnly.fd()), "buffered write failure was returned as success");
    require(fileBytes(path) == originalBytes, "failed buffered write changed disk bytes");

    saves.latchFailures = true;
    require(!safeSaveConfig(StandardPathsType::PkgConfig, "regression.conf", [](int) {
        return false;
    }), "latched failure returned true");
    require(!safeSaveAsIni(raw, "regression.conf"), "failure observer did not close write gate");
    require(fileBytes(path) == originalBytes, "post-failure write changed disk bytes");
    require(saves.records.size() == 7 && !saves.failedCapture,
            "save attempts lost ordering, duplicated notifications or escaped owner thread");
    for (const auto &entry : fs::directory_iterator(path.parent_path())) {
        require(entry.path() == path, "failed save left temporary files behind");
    }
}

int main() {
    try {
        testTransactionalLoadAndPreservation();
        testRuntimeDefaultsAndImplicitUnknowns();
        testSharedStrictParser();
        testObservedAtomicSaves();
        std::cout << "private configuration preservation regression passed\n";
        return 0;
    } catch (const std::exception &error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
