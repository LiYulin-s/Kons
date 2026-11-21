// SPDX-License-Identifier: GPL-3.0-or-later
#include "KonsHelper.h"
#include <algorithm>
#include <cerrno>
#include <climits>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <limits>
#include <sstream>
#include <system_error>
#include <fcntl.h>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>
#include <fcitx/inputpanel.h>
#include <fcitx/surroundingtext.h>
#include <fcitx-utils/capabilityflags.h>
#include <fcitx-utils/i18n.h>
#include <fcitx-utils/log.h>

namespace kons {
namespace fs = std::filesystem;
namespace {
std::string environment(const char *name) {
    const auto value = std::getenv(name);
    return value ? value : "";
}
void environment(const char *name, const fs::path &value) {
    if (::setenv(name, value.c_str(), 1) != 0) throw Error("io-error", "Unable to configure private helper environment");
}
void privateDirectory(const fs::path &path) {
    std::error_code error;
    fs::create_directories(path, error);
    if (error) throw Error("io-error", "Unable to create private input-method directory");
    struct stat st{};
    if (::lstat(path.c_str(), &st) != 0 || !S_ISDIR(st.st_mode) || st.st_uid != ::geteuid() || ::chmod(path.c_str(), 0700) != 0)
        throw Error("io-error", "Input-method directory is not an owned private directory");
}
bool missing(const fs::path &path) {
    struct stat st{};
    if (::lstat(path.c_str(), &st) == 0) return false;
    if (errno == ENOENT) return true;
    throw Error("invalid-config", "Existing configuration cannot be inspected");
}
fcitx::RawConfig checkedIni(const fs::path &path) {
    struct stat st{};
    if (::stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode) || !(st.st_mode & 0444))
        throw Error("invalid-config", "Existing configuration is unreadable");
    std::ifstream stream(path, std::ios::binary);
    fcitx::RawConfig config;
    if (!stream || !fcitx::readFromIniChecked(config, stream))
        throw Error("invalid-config", "Existing configuration has invalid INI syntax");
    return config;
}
void requireResource(const fs::path &path) {
    std::error_code error;
    if (!fs::is_regular_file(path, error) || error || fs::file_size(path, error) == 0 || error)
        throw Error("unavailable", "A required private input-method resource is missing: " + path.filename().string());
}
void relativeReference(const std::string &value) {
    const fs::path path(value);
    if (value.empty() || value.find('\0') != std::string::npos || path.is_absolute() || path.has_root_path())
        throw Error("invalid-config", "Engine resource must be a private relative reference");
    for (const auto &part : path) if (part == ".." || part == ".")
        throw Error("invalid-config", "Engine resource may not escape private resource directories");
}
fs::path privateReference(const std::string &value, std::initializer_list<fs::path> roots) {
    relativeReference(value);
    for (const auto &root : roots) {
        const auto candidate = root / value;
        if (missing(candidate)) continue;
        std::error_code error;
        const auto resolved = fs::canonical(candidate, error);
        if (error) throw Error("invalid-config", "Private engine resource cannot be resolved");
        const auto canonicalRoot = fs::weakly_canonical(root, error);
        if (error) throw Error("invalid-config", "Private engine resource directory cannot be resolved");
        const auto relative = resolved.lexically_relative(canonicalRoot);
        if (relative.empty() || relative.is_absolute() || *relative.begin() == "..")
            throw Error("invalid-config", "Engine resource resolves outside private directories");
        if (!fs::is_regular_file(resolved, error) || error || ::access(resolved.c_str(), R_OK) != 0)
            throw Error("invalid-config", "Private engine resource is unreadable");
        if (fs::file_size(resolved, error) == 0 || error)
            throw Error("invalid-config", "Private engine resource is empty or unreadable");
        return resolved;
    }
    throw Error("invalid-config", "Engine resource does not exist in private directories");
}
void validateOpenCCProfile(const fs::path &profile) {
    try {
        std::ifstream stream(profile, std::ios::binary);
        if (!stream) throw Error("invalid-config", "Private OpenCC profile is unreadable");
        const auto config = Json::parse(stream);
        std::vector<const Json *> pending{&config};
        while (!pending.empty()) {
            const auto *node = pending.back();
            pending.pop_back();
            if (node->is_object()) {
                const auto file = node->find("file");
                if (file != node->end()) {
                    if (!file->is_string()) throw Error("invalid-config", "OpenCC dictionary reference is not a string");
                    privateReference(file->get<std::string>(), {profile.parent_path()});
                }
            }
            if (node->is_object() || node->is_array())
                for (const auto &child : *node) pending.push_back(&child);
        }
    } catch (const Json::exception &) {
        throw Error("invalid-config", "Private OpenCC profile is not valid JSON");
    }
}
Json envelope(const char *kind, const std::string &type, Json requestId, KonsContextToken token, Json payload) {
    return {{"version", 1}, {"kind", kind}, {"type", type}, {"requestId", std::move(requestId)},
        {"contextId", token.contextId}, {"focusGeneration", token.focusGeneration}, {"payload", std::move(payload)}};
}
KonsContextToken tokenOf(const Json &frame) { return {id(frame.at("contextId")), id(frame.at("focusGeneration"))}; }
void nonblocking(int fd) {
    const int flags = ::fcntl(fd, F_GETFL);
    if (flags < 0 || ::fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0)
        throw Error("io-error", "Unable to make helper transport nonblocking");
}
void terminalFailure(std::string_view code, std::string_view message) noexcept {
    fcitx::setConfigWritesEnabled(false);
    try {
        const auto bytes = Protocol::frame(envelope("event", "availability", nullptr, {0, 0},
            {{"state", "Unavailable"}, {"error", {{"code", code}, {"message", message}}}}));
        nonblocking(STDOUT_FILENO);
        fcitx::EventLoop loop;
        size_t offset = 0;
        auto output = loop.addIOEvent(STDOUT_FILENO, fcitx::IOEventFlags{fcitx::IOEventFlag::Out, fcitx::IOEventFlag::Err, fcitx::IOEventFlag::Hup},
            [&](fcitx::EventSourceIO *, int, fcitx::IOEventFlags) {
                while (offset < bytes.size()) {
                    const auto count = ::write(STDOUT_FILENO, bytes.data() + offset, bytes.size() - offset);
                    if (count > 0) offset += static_cast<size_t>(count);
                    else if (count < 0 && errno == EINTR) continue;
                    else if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return true;
                    else { loop.exit(); return false; }
                }
                loop.exit();
                return false;
            });
        auto timeout = loop.addTimeEvent(CLOCK_MONOTONIC, fcitx::now(CLOCK_MONOTONIC) + 1000000, 0,
            [&](fcitx::EventSourceTime *, uint64_t) { loop.exit(); return false; });
        loop.exec();
    } catch (...) {}
}
} // namespace

RuntimePaths RuntimePaths::prepare(int argc, char **argv) {
    RuntimePaths paths;
    ::umask(0077);
    paths.prefix = fs::canonical("/proc/self/exe").parent_path().parent_path();
    if (argc != 1 && (argc != 3 || std::string_view(argv[1]) != "--prefix"))
        throw Error("invalid-message", "Usage: kons-fcitx5 [--prefix PRIVATE_PREFIX]");
    if (argc == 3 && fs::canonical(argv[2]) != paths.prefix)
        throw Error("unavailable", "Helper prefix must match its own private executable prefix");
    const fs::path home = environment("HOME");
    if (home.empty() || !home.is_absolute()) throw Error("unavailable", "An absolute HOME is required");
    auto homePath = [&](const char *variable, const char *fallback) {
        fs::path path = environment(variable);
        if (path.empty()) path = home / fallback;
        if (!path.is_absolute()) throw Error("unavailable", "XDG homes must be absolute");
        return path;
    };
    auto configHome = homePath("XDG_CONFIG_HOME", ".config");
    auto dataHome = homePath("XDG_DATA_HOME", ".local/share");
    auto cacheHome = homePath("XDG_CACHE_HOME", ".cache");
    const bool isolated = configHome.filename() == "input-method" && configHome.parent_path().filename() == "kons" &&
        fs::path(environment("FCITX_CONFIG_HOME")) == configHome / "fcitx5" &&
        fs::path(environment("FCITX_DATA_HOME")) == dataHome / "fcitx5";
    if (!isolated) { configHome /= "kons/input-method"; dataHome /= "kons/input-method"; cacheHome /= "kons/input-method"; }
    privateDirectory(configHome);
    privateDirectory(dataHome);
    privateDirectory(cacheHome);
    paths.config = configHome / "fcitx5";
    paths.data = dataHome / "fcitx5";
    paths.cache = cacheHome;
    privateDirectory(paths.config);
    privateDirectory(paths.data);
    fs::path runtime = environment("XDG_RUNTIME_DIR");
    struct stat st{};
    if (runtime.empty() || !runtime.is_absolute() || ::stat(runtime.c_str(), &st) != 0 || !S_ISDIR(st.st_mode) || st.st_uid != ::geteuid())
        throw Error("unavailable", "An owned parent XDG_RUNTIME_DIR is required");
    const bool childRuntime = runtime.filename().string().starts_with("kons-ime-") && (st.st_mode & 0777) == 0700;
    if (!childRuntime) {
        auto pattern = (runtime / "kons-ime-XXXXXX").string();
        if (!::mkdtemp(pattern.data())) throw Error("io-error", "Unable to create the helper runtime directory");
        paths.ownedRuntime = pattern;
        runtime = pattern;
    }
    environment("SKIP_FCITX_PATH", "1");
    environment("SKIP_FCITX_SYSTEM_PATH", "0");
    environment("SKIP_FCITX_USER_PATH", "0");
    environment("XDG_CONFIG_HOME", configHome);
    environment("FCITX_CONFIG_HOME", paths.config);
    environment("XDG_CONFIG_DIRS", "");
    environment("FCITX_CONFIG_DIRS", "");
    environment("XDG_DATA_HOME", dataHome);
    environment("FCITX_DATA_HOME", paths.data);
    environment("XDG_DATA_DIRS", paths.prefix / "share");
    environment("FCITX_DATA_DIRS", paths.prefix / "share/fcitx5");
    environment("FCITX_ADDON_DIRS", paths.prefix / "lib/fcitx5");
    environment("LIBIME_MODEL_DIRS", paths.prefix / "lib/libime");
    environment("XDG_CACHE_HOME", cacheHome);
    environment("XDG_RUNTIME_DIR", runtime);
    environment("FCITX_LOG_LEVELS", "*=1");
    fcitx::Log::setLogRule("*=1");
    fcitx::Log::setLogStream(std::cerr);
    const auto locale = paths.prefix / "share/locale";
    fcitx::registerDomain("fcitx5", locale);
    fcitx::registerDomain("fcitx5-chinese-addons", locale);
    fcitx::registerDomain("fcitx5-android", locale);
    return paths;
}

void RuntimePaths::preflight() const {
    for (const auto name : {"config", "profile"}) if (!missing(config / name)) checkedIni(config / name);
    std::error_code error;
    for (fs::recursive_directory_iterator iterator(config, error), end; iterator != end; iterator.increment(error)) {
        if (error) throw Error("invalid-config", "Private configuration directory is unreadable");
        if (iterator->path().extension() != ".conf") continue;
        const auto tree = checkedIni(iterator->path());
        if (iterator->path().parent_path() == config / "table") {
            if (const auto file = tree.get("Table/File"))
                privateReference(file->value(), {data, prefix / "share/fcitx5"});
        }
        if (iterator->path() == config / "conf/chttrans.conf") {
            for (const auto key : {"OpenCCS2TProfile", "OpenCCT2SProfile"}) {
                const auto profile = tree.get(key);
                if (profile && !profile->value().empty() && profile->value() != "default")
                    validateOpenCCProfile(privateReference(profile->value(), {data.parent_path() / "opencc", prefix / "share/opencc"}));
            }
        }
    }
    if (error) throw Error("invalid-config", "Private configuration directory is unreadable");
}
void RuntimePaths::ensureInitialProfile() const {
    const auto profile = config / "profile";
    if (!missing(profile)) return;
    const std::string contents = "[Groups/0]\nName=Default\nDefault Layout=us\nDefaultIM=pinyin\n\n"
        "[Groups/0/Items/0]\nName=keyboard-us\n\n[Groups/0/Items/1]\nName=pinyin\n\n"
        "[GroupOrder]\n0=Default\n\n[Kons]\nCurrentInputMethod=keyboard-us\n";
    const int fd = ::open(profile.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) {
        if (errno == EEXIST) { checkedIni(profile); return; }
        throw Error("io-error", "Unable to create the initial private profile");
    }
    size_t offset = 0;
    bool success = true;
    while (offset < contents.size()) {
        const auto count = ::write(fd, contents.data() + offset, contents.size() - offset);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) { success = false; break; }
        offset += static_cast<size_t>(count);
    }
    if (::fsync(fd) != 0) success = false;
    if (::close(fd) != 0) success = false;
    if (!success) throw Error("io-error", "Unable to persist the initial private profile");
}

RuntimePaths::RuntimePaths(RuntimePaths &&other) noexcept
    : prefix(std::move(other.prefix)), config(std::move(other.config)), data(std::move(other.data)),
      cache(std::move(other.cache)), ownedRuntime(std::move(other.ownedRuntime)) {
    other.ownedRuntime.clear();
}
RuntimePaths::~RuntimePaths() {
    if (!ownedRuntime.empty()) {
        std::error_code ignored;
        fs::remove_all(ownedRuntime, ignored);
    }
}

Helper::Helper(RuntimePaths paths)
    : paths_(std::move(paths)), protocol_(paths_.prefix / "share/kons/kons-im-v1.json") {}
Helper::~Helper() {
    fcitx::setConfigSaveObserver(nullptr, nullptr);
    fcitx::setConfigWritesEnabled(false);
}

void Helper::startup() {
    paths_.preflight();
    paths_.ensureInitialProfile();
    for (const auto file : {"share/libime/sc.dict", "share/libime/extb.dict", "lib/libime/zh_CN.lm", "lib/libime/zh_CN.lm.predict",
        "share/fcitx5/spell/en_dict.fscd", "share/fcitx5/pinyinhelper/py_stroke.mb", "share/fcitx5/pinyinhelper/py_table.mb",
        "share/fcitx5/inputmethod/pinyin.conf", "share/fcitx5/inputmethod/shuangpin.conf",
        "share/fcitx5/inputmethod/wbx.conf", "share/opencc/s2t.json", "share/opencc/t2s.json"}) requireResource(paths_.prefix / file);
    for (const auto &entry : fs::directory_iterator(paths_.prefix / "share/fcitx5/inputmethod")) {
        if (entry.path().extension() != ".conf") continue;
        const auto manifest = checkedIni(entry.path());
        if (const auto file = manifest.get("Table/File"))
            privateReference(file->value(), {paths_.data, paths_.prefix / "share/fcitx5"});
    }
    for (const auto &entry : fs::directory_iterator(paths_.prefix / "share/opencc"))
        if (entry.path().extension() == ".json") validateOpenCCProfile(entry.path());
    fcitx::setConfigWritesEnabled(true);
    fcitx::setConfigSaveObserver(&Helper::observedSave, this);
    std::string enabled = "--enable=";
    for (const auto name : KonsAllowedAddons) { if (enabled.back() != '=') enabled += ','; enabled += name; }
    std::array<std::string, 3> arguments = {"kons-fcitx5", "--disable=all", std::move(enabled)};
    std::array<char *, 3> argv = {arguments[0].data(), arguments[1].data(), arguments[2].data()};
    controller_.startup(static_cast<int>(argv.size()), argv.data(), [this](auto frontend) { setupCallbacks(frontend); });
    for (const auto name : KonsAllowedAddons) {
        if (!controller_.instance().addonManager().addon(std::string(name), true))
            throw Error("unavailable", "A required private input-method addon failed to load: " + std::string(name));
    }
    if (saveFailed_) throw Error("io-error", "Native initialization could not persist private configuration");
    nonblocking(STDIN_FILENO);
    nonblocking(STDOUT_FILENO);
    auto &loop = controller_.instance().eventLoop();
    faultDefer_ = loop.addDeferEvent([this](fcitx::EventSource *) {
        fail("io-error", "A native configuration save failed; this session cannot continue");
        return false;
    });
    faultDefer_->setEnabled(false);
    input_ = loop.addIOEvent(STDIN_FILENO, fcitx::IOEventFlags{fcitx::IOEventFlag::In, fcitx::IOEventFlag::Hup, fcitx::IOEventFlag::Err},
        [this](fcitx::EventSourceIO *, int, fcitx::IOEventFlags) { return readInput(); });
    output_ = loop.addIOEvent(STDOUT_FILENO, fcitx::IOEventFlags{fcitx::IOEventFlag::Out, fcitx::IOEventFlag::Err, fcitx::IOEventFlag::Hup},
        [this](fcitx::EventSourceIO *, int, fcitx::IOEventFlags) { return writeOutput(); });
    output_->setEnabled(!outputQueue_.empty());
    controller_.instance().setRunning(true);
    startupComplete_ = true;
}

int Helper::run() {
    startup();
    const bool loopSucceeded = controller_.instance().eventLoop().exec();
    loopExited_ = true;
    controller_.instance().setRunning(false);
    input_.reset(); output_.reset(); faultDefer_.reset(); drainTimeout_.reset();
    if (!loopSucceeded || !draining_) fail("unavailable", "The private input-method event loop stopped unexpectedly");
    // Instance's existing exit event has now performed the one normal save.
    // Only now may shutdown report success. A second, engine-free native loop
    // drains the final frames without re-entering Fcitx initialization/exit-save.
    if (!failed_) {
        if (saveFailed_) fail("io-error", "Native shutdown could not persist private configuration");
        else {
            try {
                if (shutdownRequest_) verifyProfileSave();
                queue(envelope("event", "availability", shutdownRequest_ ? shutdownRequest_->at("requestId") : Json(nullptr), {0, 0}, {{"state", "Closed"}}));
                if (shutdownRequest_) reply(*shutdownRequest_, Json::object());
            } catch (const Error &error) { fail(error.code, error.what()); }
            catch (...) { fail("io-error", "Unable to verify native shutdown persistence"); }
        }
    }
    request_ = nullptr;
    recordingSaves_ = false;
    if (!outputQueue_.empty()) {
        drainLoop_ = std::make_unique<fcitx::EventLoop>();
        output_ = drainLoop_->addIOEvent(STDOUT_FILENO, fcitx::IOEventFlags{fcitx::IOEventFlag::Out, fcitx::IOEventFlag::Err, fcitx::IOEventFlag::Hup},
            [this](fcitx::EventSourceIO *, int, fcitx::IOEventFlags) { return writeOutput(); });
        drainTimeout_ = drainLoop_->addTimeEvent(CLOCK_MONOTONIC, fcitx::now(CLOCK_MONOTONIC) + 1000000, 0,
            [this](fcitx::EventSourceTime *, uint64_t) { exitCode_ = 1; drainLoop_->exit(); return false; });
        if (!drainLoop_->exec() || !outputQueue_.empty()) exitCode_ = 1;
        output_.reset(); drainTimeout_.reset(); drainLoop_.reset();
    }
    return exitCode_;
}

void Helper::observedSave(void *opaque, const fs::path &path, bool success) noexcept {
    auto &self = *static_cast<Helper *>(opaque);
    try {
        if (self.recordingSaves_) self.commandSaves_.push_back(path.lexically_normal());
        if (!success) {
            self.saveFailed_ = true;
            fcitx::setConfigWritesEnabled(false);
            if (self.input_) self.input_->setEnabled(false);
            if (self.faultDefer_) self.faultDefer_->setEnabled(true);
        }
    } catch (...) {
        self.saveFailed_ = true;
        fcitx::setConfigWritesEnabled(false);
        if (self.faultDefer_) self.faultDefer_->setEnabled(true);
    }
}


void Helper::setupCallbacks(fcitx::AddonInstance *frontend) {
    KonsFrontendCallbacks callbacks;
    callbacks.commit = [this](auto token, const auto &text, int cursor) { callback([&] {
        Json commit{{"text", text}};
        if (cursor >= 0) {
            if (static_cast<size_t>(cursor) > scalarCount(text)) throw Error("unavailable", "Engine returned an invalid commit cursor");
            commit["cursorCodePoints"] = cursor;
        }
        emit(token, "edit", {{"surroundingRevision", contexts_.at(token.contextId).surroundingRevision ? Json(*contexts_.at(token.contextId).surroundingRevision) : Json(nullptr)}, {"commit", std::move(commit)}});
    }); };
    callbacks.preedit = [this](auto token, const fcitx::Text &text) { callback([&] {
        const auto value = text.toString();
        const auto cursor = text.cursor();
        if (cursor >= 0) scalarOffset(value, static_cast<size_t>(cursor));
        emit(token, "edit", {{"surroundingRevision", contexts_.at(token.contextId).surroundingRevision ? Json(*contexts_.at(token.contextId).surroundingRevision) : Json(nullptr)},
            {"preedit", {{"text", value}, {"cursorBeginBytes", cursor}, {"cursorEndBytes", cursor}}}});
    }); };
    callbacks.deleteSurrounding = [this](auto token, int offset, unsigned int length) { callback([&] {
        const auto revision = contexts_.at(token.contextId).surroundingRevision;
        emit(token, "edit", {{"surroundingRevision", revision ? Json(*revision) : Json(nullptr)},
            {"delete", {{"offsetCodePoints", offset}, {"lengthCodePoints", length}}}});
    }); };
    callbacks.forward = [this](auto token, const fcitx::Key &key, bool release, int time) { callback([&] {
        Json payload{{"keysym", static_cast<uint32_t>(key.sym())}, {"states", static_cast<uint32_t>(key.states())},
            {"pressed", !release}, {"timeMillis", static_cast<uint32_t>(time)}};
        if (key.code() >= 8) payload["evdevCode"] = key.code() - 8;
        emit(token, "forward-key", std::move(payload));
    }); };
    callbacks.candidates = [this](auto token, const KonsCandidates &snapshot) { callback([&] {
        auto &state = contexts_.at(token.contextId);
        state.candidateRevision = snapshot.revision;
        state.paged = snapshot.paged;
        emit(token, "candidates", candidates(snapshot));
    }); };
    callbacks.inputMethod = [this](auto token, const InputMethodStatus &status) { callback([&] {
        emit(token, "input-method-changed", {{"id", status.uniqueName}, {"name", status.name}});
    }); };
    callbacks.status = [this](auto token, const auto &items) { callback([&] { emit(token, "status-actions", {{"items", actions(items)}}); }); };
    callbacks.selector = [this](auto token) { callback([&] { emit(token, "request-input-method-selector", Json::object()); }); };
    callbacks.failure = [this](const char *code) { fail(code, "An engine frontend callback failed"); };
    frontend->call<fcitx::IAndroidFrontend::setCallbacks>(callbacks);
}

void Helper::queue(Json frame) {
    auto bytes = Protocol::frame(frame);
    if (queuedBytes_ + bytes.size() > 8 * MaximumFrame) throw Error("unavailable", "Helper output queue limit exceeded", true);
    queuedBytes_ += bytes.size();
    outputQueue_.push_back(std::move(bytes));
    if (output_) output_->setEnabled(true);
}
void Helper::reply(const Json &request, Json payload) {
    queue(envelope("reply", request.at("type").get<std::string>(), request.at("requestId"), tokenOf(request), std::move(payload)));
}
void Helper::emit(KonsContextToken token, const char *type, Json payload) {
    if (failed_ || saveFailed_ || !active_ || *active_ != token) return;
    const auto found = contexts_.find(token.contextId);
    if (found == contexts_.end() || !found->second.active || found->second.generation != token.focusGeneration) return;
    queue(envelope("event", type, request_ ? request_->at("requestId") : Json(nullptr), token, std::move(payload)));
}
void Helper::clearComposition(KonsContextToken token) {
    context(token);
    controller_.frontend().call<fcitx::IAndroidFrontend::resetInputContext>();
}

void Helper::consume(const char *bytes, size_t size) {
    size_t offset = 0;
    while (offset < size && !draining_) {
        if (headerSize_ < 4) {
            const auto count = std::min(size - offset, 4 - headerSize_);
            std::memcpy(header_.data() + headerSize_, bytes + offset, count);
            offset += count; headerSize_ += count;
            if (headerSize_ < 4) continue;
            bodySize_ = (static_cast<uint32_t>(header_[0]) << 24) | (static_cast<uint32_t>(header_[1]) << 16) |
                (static_cast<uint32_t>(header_[2]) << 8) | header_[3];
            if (!bodySize_ || bodySize_ > MaximumFrame) throw Error("invalid-message", "Invalid frame byte length", true);
            body_.clear(); body_.reserve(bodySize_);
        }
        const auto count = std::min(size - offset, static_cast<size_t>(bodySize_) - body_.size());
        body_.append(bytes + offset, count); offset += count;
        if (body_.size() == bodySize_) {
            auto request = protocol_.parse(body_);
            headerSize_ = 0; bodySize_ = 0; body_.clear();
            dispatch(std::move(request));
        }
    }
}
bool Helper::readInput() {
    try {
        if (saveFailed_) { fail("io-error", "A native configuration save failed"); return false; }
        std::array<char, 16384> bytes{};
        size_t dispatchedBytes = 0;
        while (!draining_ && dispatchedBytes < 65536) {
            const auto count = ::read(STDIN_FILENO, bytes.data(), bytes.size());
            if (count > 0) {
                dispatchedBytes += static_cast<size_t>(count);
                consume(bytes.data(), static_cast<size_t>(count));
            }
            else if (count == 0) {
                if (headerSize_ || !body_.empty()) throw Error("invalid-message", "Truncated frame at EOF", true);
                draining_ = true;
                controller_.frontend().call<fcitx::IAndroidFrontend::suppressOutput>(true);
                controller_.exit();
                return false;
            } else if (errno == EINTR) continue;
            else if (errno == EAGAIN || errno == EWOULDBLOCK) return true;
            else throw Error("io-error", "Helper stdin failed", true);
        }
    } catch (const Error &error) { fail(error.code, error.what()); }
    catch (...) { fail("unavailable", "Helper input processing failed"); }
    return !draining_;
}
bool Helper::outputDrained() {
    if (!outputQueue_.empty()) return false;
    if (output_) output_->setEnabled(false);
    if (draining_) {
        if (loopExited_) { if (drainLoop_) drainLoop_->exit(); }
        else controller_.exit(exitCode_);
    }
    return true;
}
bool Helper::writeOutput() {
    while (!outputQueue_.empty()) {
        const auto &bytes = outputQueue_.front();
        const auto count = ::write(STDOUT_FILENO, bytes.data() + outputOffset_, bytes.size() - outputOffset_);
        if (count > 0) {
            outputOffset_ += static_cast<size_t>(count); queuedBytes_ -= static_cast<size_t>(count);
            if (outputOffset_ == bytes.size()) { outputQueue_.pop_front(); outputOffset_ = 0; }
        } else if (count < 0 && errno == EINTR) continue;
        else if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return true;
        else {
            failed_ = true; exitCode_ = 1; draining_ = true;
            outputQueue_.clear(); queuedBytes_ = 0; outputOffset_ = 0;
            fcitx::setConfigWritesEnabled(false);
            if (loopExited_) { if (drainLoop_) drainLoop_->exit(); }
            else controller_.exit(1);
            return false;
        }
    }
    outputDrained();
    return !draining_;
}

void Helper::drainAndStop(int code, bool save) {
    draining_ = true; exitCode_ = code;
    if (input_) input_->setEnabled(false);
    if (!save) fcitx::setConfigWritesEnabled(false);
    controller_.frontend().call<fcitx::IAndroidFrontend::suppressOutput>(true);
    if (loopExited_) return;
    drainTimeout_ = controller_.instance().eventLoop().addTimeEvent(CLOCK_MONOTONIC, fcitx::now(CLOCK_MONOTONIC) + 1000000, 0,
        [this](fcitx::EventSourceTime *, uint64_t) { controller_.exit(exitCode_); return false; });
    outputDrained();
}
void Helper::fail(std::string_view code, std::string_view message) noexcept {
    if (failed_) return;
    failed_ = true; exitCode_ = 1;
    fcitx::setConfigWritesEnabled(false);
    try {
        if (request_) reply(*request_, errorPayload(code, message));
        else if (shutdownRequest_) reply(*shutdownRequest_, errorPayload(code, message));
        queue(envelope("event", "availability", nullptr, {0, 0}, {{"state", "Unavailable"}, {"error", {{"code", code}, {"message", message}}}}));
        drainAndStop(1, false);
    } catch (...) {
        draining_ = true;
        if (loopExited_) { if (drainLoop_) drainLoop_->exit(); }
        else if (startupComplete_) controller_.exit(1);
    }
}

Helper::Context &Helper::context(KonsContextToken token, bool requireActive) {
    const auto found = contexts_.find(token.contextId);
    if (found == contexts_.end()) throw Error("unknown-context", "Input context does not exist");
    if (found->second.generation != token.focusGeneration || (requireActive && (!found->second.active || !active_ || *active_ != token)))
        throw Error("stale-context", "Input context generation is not active");
    return found->second;
}

void Helper::dispatch(Json request) {
    struct RequestScope {
        const Json *&slot;
        bool &recording;
        bool released = false;
        ~RequestScope() { if (!released) { slot = nullptr; recording = false; } }
    } scope{request_, recordingSaves_};
    try {
        protocol_.validateRequest(request);
        if (!hello_ && request.at("type") != "hello") throw Error("unavailable", "hello must precede all other requests");
        if (hello_ && request.at("type") == "hello") throw Error("invalid-message", "hello has already completed");
        if (saveFailed_) throw Error("io-error", "A previous native save failed", true);
        request_ = &request;
        commandSaves_.clear(); recordingSaves_ = true;
        if (request.at("type") == "shutdown") {
            shutdownRequest_ = request;
            request_ = &*shutdownRequest_;
            draining_ = true;
            input_->setEnabled(false);
            controller_.frontend().call<fcitx::IAndroidFrontend::suppressOutput>(true);
            controller_.exit();
            scope.released = true;
            return;
        }
        auto result = command(request);
        controller_.instance().flushUI();
        if (saveFailed_) throw Error("io-error", "Native configuration could not be persisted", true);
        if (!failed_) reply(request, std::move(result));
        request_ = nullptr; recordingSaves_ = false;
    } catch (const Error &error) {
        if (saveFailed_) fail("io-error", "A native configuration save failed");
        else if (error.fatal || error.code == "io-error") fail(error.code, error.what());
        else {
            controller_.instance().flushUI();
            reply(request, errorPayload(error.code, error.what()));
        }
        request_ = nullptr; recordingSaves_ = false;
    } catch (const fcitx::ConfigValidationError &) {
        controller_.instance().flushUI();
        if (saveFailed_ || (request.at("type") == "set-config" && !commandSaves_.empty()))
            fail("io-error", "Native configuration failed validation after a save attempt");
        else if (!failed_)
            reply(request, errorPayload("invalid-config", "Native configuration validation failed"));
        request_ = nullptr; recordingSaves_ = false;
    } catch (const std::invalid_argument &) {
        reply(request, errorPayload("invalid-message", "Engine operation arguments are invalid"));
        request_ = nullptr; recordingSaves_ = false;
    } catch (...) {
        fail("unavailable", "Native command execution failed");
        request_ = nullptr; recordingSaves_ = false;
    }
}

void Helper::updateContext(const Json &payload, KonsContextToken token) {
    auto &state = context(token, false);
    auto *ic = controller_.frontend().call<fcitx::IAndroidFrontend::inputContext>(token);
    if (!ic) throw Error("stale-context", "Input context generation is no longer available");
    auto flags = fcitx::CapabilityFlags(id(payload.at("capabilities")));
    flags = flags.unset(fcitx::CapabilityFlag::ClientUnfocusCommit).unset(fcitx::CapabilityFlag::KeyEventOrderFix);
    flags |= fcitx::CapabilityFlag::ClientSideInputPanel;
    flags |= fcitx::CapabilityFlag::ReportKeyRepeat;
    const auto purpose = payload.at("purpose").get<std::string>();
    if (purpose == "alpha") flags |= fcitx::CapabilityFlag::Alpha;
    else if (purpose == "digits") flags |= fcitx::CapabilityFlag::Digit;
    else if (purpose == "number") flags |= fcitx::CapabilityFlag::Number;
    else if (purpose == "phone") flags |= fcitx::CapabilityFlag::Dialable;
    else if (purpose == "url") flags |= fcitx::CapabilityFlag::Url;
    else if (purpose == "email") flags |= fcitx::CapabilityFlag::Email;
    else if (purpose == "name") flags |= fcitx::CapabilityFlag::Name;
    else if (purpose == "password" || purpose == "pin") flags |= fcitx::CapabilityFlag::Password;
    else if (purpose == "date" || purpose == "datetime") flags |= fcitx::CapabilityFlag::Date;
    else if (purpose == "time") flags |= fcitx::CapabilityFlag::Time;
    else if (purpose == "terminal") flags |= fcitx::CapabilityFlag::Terminal;
    const auto hints = id(payload.at("hints"));
    if (hints & 1) flags |= fcitx::CapabilityFlag::WordCompletion;
    if (hints & 2) flags |= fcitx::CapabilityFlag::SpellCheck;
    if (hints & 4) flags |= fcitx::CapabilityFlag::UppwercaseSentences;
    if (hints & 8) flags |= fcitx::CapabilityFlag::Lowercase;
    if (hints & 16) flags |= fcitx::CapabilityFlag::Uppercase;
    if (hints & 32) flags |= fcitx::CapabilityFlag::UppercaseWords;
    if (hints & 64) flags |= fcitx::CapabilityFlag::Password;
    if (hints & 128) flags |= fcitx::CapabilityFlag::Sensitive;
    if (hints & 256) flags |= fcitx::CapabilityFlag::Alpha;
    if (hints & 512) flags |= fcitx::CapabilityFlag::Multiline;
    const auto &surrounding = payload.at("surrounding");
    auto &nativeSurrounding = ic->surroundingText();
    bool surroundingChanged = false;
    if (surrounding.is_null()) {
        flags = flags.unset(fcitx::CapabilityFlag::SurroundingText);
        surroundingChanged = nativeSurrounding.isValid();
        if (surroundingChanged) nativeSurrounding.invalidate();
        state.surroundingRevision.reset();
    } else {
        const auto &text = surrounding.at("text").get_ref<const std::string &>();
        if (text.size() > 4000) throw Error("invalid-message", "Surrounding text exceeds 4000 UTF-8 bytes");
        const auto cursor = scalarOffset(text, id(surrounding.at("cursorBytes")));
        const auto anchor = scalarOffset(text, id(surrounding.at("anchorBytes")));
        surroundingChanged = !nativeSurrounding.isValid() || nativeSurrounding.text() != text ||
            nativeSurrounding.cursor() != cursor || nativeSurrounding.anchor() != anchor;
        if (surroundingChanged)
            nativeSurrounding.setText(text, static_cast<unsigned>(cursor), static_cast<unsigned>(anchor));
        state.surroundingRevision = id(surrounding.at("revision"));
    }
    ic->setCapabilityFlags(flags);
    // The shell owns the actual keyboard, not a second Fcitx UI addon.
    const bool oskVisible = payload.at("oskVisible").get<bool>();
    ic->setClientControlVirtualkeyboardShow(oskVisible);
    ic->setClientControlVirtualkeyboardHide(!oskVisible);
    const auto &rectangle = payload.at("cursorRect");
    if (!rectangle.is_null()) {
        for (const auto name : {"x", "y", "width", "height"}) {
            const auto value = rectangle.at(name).get<double>();
            if (value < INT_MIN / 2.0 || value > INT_MAX / 2.0) throw Error("invalid-message", "Cursor rectangle exceeds native range");
        }
        if (rectangle.at("width").get<double>() < 0 || rectangle.at("height").get<double>() < 0)
            throw Error("invalid-message", "Cursor rectangle has negative dimensions");
        ic->setCursorRect(fcitx::Rect(static_cast<int>(std::floor(rectangle.at("x").get<double>())),
            static_cast<int>(std::floor(rectangle.at("y").get<double>())), static_cast<int>(std::ceil(rectangle.at("width").get<double>())),
            static_cast<int>(std::ceil(rectangle.at("height").get<double>()))));
    }
    if (surroundingChanged) ic->updateSurroundingText();
}

Json Helper::command(const Json &request) {
    const auto type = request.at("type").get<std::string>();
    const auto &payload = request.at("payload");
    const auto token = tokenOf(request);
    auto &frontend = controller_.frontend();
    if (type == "hello") {
        hello_ = true;
        return {{"version", 1}, {"pin", AndroidSourcePin}, {"state", "Ready"}};
    }
    if (type == "list-input-methods") return methods();
    if (type == "list-addons") {
        Json items = Json::array();
        for (const auto &addon : controller_.getAddons()) {
            std::string category;
            switch (addon.info->category()) {
            case fcitx::AddonCategory::InputMethod: category = "input-method"; break;
            case fcitx::AddonCategory::Frontend: category = "frontend"; break;
            case fcitx::AddonCategory::Loader: category = "loader"; break;
            case fcitx::AddonCategory::Module: category = "module"; break;
            case fcitx::AddonCategory::UI: category = "ui"; break;
            }
            items.push_back({{"id", addon.info->uniqueName()}, {"name", addon.info->name().match()}, {"category", category},
                {"configurable", addon.info->isConfigurable()}, {"available", addon.enabled}});
        }
        return {{"items", std::move(items)}};
    }
    if (type == "get-config" || type == "set-config") return configuration(payload, type == "set-config");
    if (type == "set-enabled-input-methods" || type == "set-current-input-method") {
        if (type == "set-enabled-input-methods") controller_.setEnabledInputMethods(payload.at("ids").get<std::vector<std::string>>());
        else controller_.setInputMethod(payload.at("id").get<std::string>());
        verifyProfileSave();
        const auto entry = controller_.instance().inputMethodManager().entry(controller_.currentInputMethod());
        queue(envelope("event", "input-method-changed", request.at("requestId"), active_.value_or(KonsContextToken{0, 0}),
            {{"id", entry->uniqueName()}, {"name", entry->name()}}));
        return Json::object();
    }
    if (type == "save") { controller_.save(); verifyProfileSave(); return Json::object(); }
    if (type == "create-context") {
        if (contexts_.contains(token.contextId)) throw Error("stale-context", "Input context ID is already allocated");
        const auto appId = payload.at("appId").get<std::string>();
        if (appId.find('\0') != std::string::npos) throw Error("invalid-message", "Application label contains NUL");
        contexts_.emplace(token.contextId, Context{token.focusGeneration});
        try { frontend.call<fcitx::IAndroidFrontend::createInputContext>(token, appId); }
        catch (...) { contexts_.erase(token.contextId); throw; }
        return Json::object();
    }
    if (type == "activate-context" || type == "deactivate-context" || type == "destroy-context") {
        auto found = contexts_.find(token.contextId);
        if (found == contexts_.end()) throw Error("unknown-context", "Input context does not exist");
        auto &state = found->second;
        if (token.focusGeneration < state.generation || (type == "activate-context" && state.activated && token.focusGeneration <= state.generation))
            throw Error("stale-context", "Context lifecycle generation is stale");
        if (type == "activate-context") {
            if (active_) contexts_.at(active_->contextId).active = false;
            if (state.activated) state.surroundingRevision.reset();
            state.generation = token.focusGeneration;
            state.active = true;
            state.activated = true;
            state.candidateRevision = 0;
            state.paged = true;
            active_ = token;
            frontend.call<fcitx::IAndroidFrontend::activateInputContext>(token);
            controller_.applyCurrentInputMethod();
            controller_.instance().flushUI();
            if (const auto status = controller_.inputMethodStatus())
                emit(token, "input-method-changed", {{"id", status->uniqueName}, {"name", status->name}});
            emit(token, "candidates", candidates(frontend.call<fcitx::IAndroidFrontend::candidateSnapshot>(0, 16)));
        } else {
            state.active = false; state.generation = token.focusGeneration;
            state.surroundingRevision.reset();
            if (active_ && active_->contextId == token.contextId) active_.reset();
            if (type == "deactivate-context") frontend.call<fcitx::IAndroidFrontend::deactivateInputContext>(token);
            else { frontend.call<fcitx::IAndroidFrontend::destroyInputContext>(token); contexts_.erase(found); }
        }
        return Json::object();
    }
    if (type == "update-context") { updateContext(payload, token); return Json::object(); }
    auto &state = context(token);
    if (type == "key") {
        auto states = fcitx::KeyStates(payload.at("states").get<uint32_t>());
        if (payload.at("source") == "osk") states |= fcitx::KeyState::Virtual;
        if (payload.at("repeat").get<bool>()) states |= fcitx::KeyState::Repeat;
        const auto code = payload.at("evdevCode").get<uint32_t>();
        if (code > INT_MAX - 8) throw Error("invalid-message", "evdev code exceeds native range");
        const auto unicode = payload.at("unicode").get<uint32_t>();
        if (unicode >= 0xd800 && unicode <= 0xdfff) throw Error("invalid-message", "Key unicode is not a scalar");
        const auto sym = static_cast<fcitx::KeySym>(payload.at("keysym").get<uint32_t>());
        const auto time = static_cast<int>(static_cast<uint32_t>(id(payload.at("timeMillis"))));
        const fcitx::Key key(sym, states, payload.at("source") == "osk" ? 0 : static_cast<int>(code) + 8);
        return {{"consumed", controller_.sendKey(key, !payload.at("pressed").get<bool>(), time)}};
    }
    if (type == "reset") { clearComposition(token); return Json::object(); }
    if (type == "move-preedit-cursor") {
        frontend.call<fcitx::IAndroidFrontend::repositionCursor>(nativeIndex(payload.at("cursor")));
        return Json::object();
    }
    if (type == "candidate-mode") {
        frontend.call<fcitx::IAndroidFrontend::setCandidatePagingMode>(payload.at("mode") == "paged" ? 1 : 0);
        return Json::object();
    }
    if (type == "status-actions") return {{"items", actions(controller_.statusAreaActions())}};
    if (type == "activate-status-action") {
        if (!controller_.activateAction(payload.at("actionId").get<int>())) throw Error("invalid-message", "Status action ID is not available");
        return Json::object();
    }
    if (id(payload.at("candidateRevision")) != state.candidateRevision || (payload.at("mode") == "paged") != state.paged)
        throw Error("stale-candidates", "Candidate revision or mode has changed (received " +
            std::to_string(id(payload.at("candidateRevision"))) + ", current " +
            std::to_string(state.candidateRevision) + ")");
    if (type == "candidates") {
        const int offset = nativeIndex(payload.at("offset"));
        const int limit = payload.at("limit").get<int>();
        return candidates(frontend.call<fcitx::IAndroidFrontend::candidateSnapshot>(offset, limit));
    }
    if (type == "select-candidate") {
        if (!frontend.call<fcitx::IAndroidFrontend::selectCandidate>(nativeIndex(payload.at("index"))))
            throw Error("stale-candidates", "Candidate index is not available");
    } else if (type == "candidate-actions") {
        return {{"items", candidateActions(frontend.call<fcitx::IAndroidFrontend::getCandidateActions>(nativeIndex(payload.at("index"))))}};
    } else if (type == "candidate-action") {
        if (!frontend.call<fcitx::IAndroidFrontend::triggerCandidateAction>(nativeIndex(payload.at("index")), payload.at("actionId").get<int>()))
            throw Error("stale-candidates", "Candidate action ID is not available");
    } else if (type == "candidate-tab") {
        if (!frontend.call<fcitx::IAndroidFrontend::triggerCandidateListTabAction>(payload.at("tabId").get<int>()))
            throw Error("stale-candidates", "Candidate tab ID is not available");
    } else if (type == "page-candidates") {
        if (!frontend.call<fcitx::IAndroidFrontend::offsetCandidatePage>(payload.at("delta").get<int>()))
            throw Error("stale-candidates", "Candidate page is not available");
    }
    return Json::object();
}

Json Helper::candidates(const KonsCandidates &snapshot) const {
    Json items = Json::array();
    for (size_t index = 0; index < snapshot.items.size(); ++index) {
        const auto &item = snapshot.items[index];
        items.push_back({{"label", item.label}, {"text", item.text}, {"comment", item.comment},
            {"spaceBetweenComment", item.spaceBetweenComment}, {"index", snapshot.offset + index}});
    }
    Json tabs = Json::array();
    for (const auto &tab : snapshot.tabs) {
        if (!tab.isSeparator) tabs.push_back({{"id", tab.id}, {"text", tab.text}, {"selected", tab.isChecked}});
    }
    const char *layout = snapshot.layoutHint == fcitx::CandidateLayoutHint::Vertical ? "vertical" :
        snapshot.layoutHint == fcitx::CandidateLayoutHint::Horizontal ? "horizontal" : "not-set";
    return {{"candidateRevision", snapshot.revision}, {"mode", snapshot.paged ? "paged" : "bulk"}, {"items", std::move(items)},
        {"cursorIndex", snapshot.cursorIndex}, {"hasPrev", snapshot.hasPrev}, {"hasNext", snapshot.hasNext}, {"total", snapshot.total},
        {"layoutHint", layout}, {"auxiliary", snapshot.auxiliary}, {"tabs", std::move(tabs)}};
}
Json Helper::actions(const std::vector<ActionEntity> &items) const {
    Json result = Json::array();
    for (const auto &item : items) {
        Json value{{"id", item.id}, {"text", item.shortText.empty() ? item.longText : item.shortText}, {"isSeparator", item.isSeparator},
            {"icon", item.icon}, {"isCheckable", item.isCheckable}, {"isChecked", item.isChecked}};
        if (item.menu) value["menu"] = actions(*item.menu);
        result.push_back(std::move(value));
    }
    return result;
}
Json Helper::candidateActions(const std::vector<CandidateActionEntity> &items) const {
    Json result = Json::array();
    for (const auto &item : items) result.push_back({{"id", item.id}, {"text", item.text}, {"isSeparator", item.isSeparator},
        {"icon", item.icon}, {"isCheckable", item.isCheckable}, {"isChecked", item.isChecked}});
    return result;
}
Json Helper::methods() {
    Json available = Json::array();
    for (const auto entry : controller_.availableInputMethods()) available.push_back({{"id", entry->uniqueName()}, {"name", entry->name()},
        {"nativeName", entry->nativeName()}, {"icon", entry->icon()}, {"label", entry->label()}, {"languageCode", entry->languageCode()},
        {"addon", entry->addon()}, {"configurable", entry->isConfigurable()}});
    Json enabled = Json::array();
    for (const auto entry : controller_.listInputMethods()) enabled.push_back(entry->uniqueName());
    return {{"available", std::move(available)}, {"enabled", std::move(enabled)}, {"current", controller_.currentInputMethod()}};
}

void Helper::checkResourceReferences(const fcitx::RawConfig &cfg, const std::string &scope, const std::string &name) {
    if (scope == "input-method") {
        const auto entry = controller_.instance().inputMethodManager().entry(name);
        if (entry && entry->addon() == "table") {
            if (const auto file = cfg.get("File"))
                privateReference(file->value(), {paths_.data, paths_.prefix / "share/fcitx5"});
        }
    }
    if (name == "chttrans" && scope == "addon") {
        for (const auto key : {"OpenCCS2TProfile", "OpenCCT2SProfile"}) {
            const auto value = cfg.get(key);
            if (!value || value->value().empty() || value->value() == "default") continue;
            validateOpenCCProfile(privateReference(value->value(), {paths_.data.parent_path() / "opencc", paths_.prefix / "share/opencc"}));
        }
    }
}

Json Helper::configuration(const Json &payload, bool write) {
    const auto scope = payload.at("scope").get<std::string>();
    const auto name = payload.value("name", std::string());
    const auto path = payload.value("path", std::string());
    if ((scope == "global" && (!name.empty() || !path.empty())) || (scope != "global" && name.empty()) ||
        (scope != "subconfig" && !path.empty()) || (scope == "subconfig" && path.empty()))
        throw Error("invalid-config", "Configuration address is invalid");
    if (name.find_first_of("/\\") != std::string::npos || name.find('\0') != std::string::npos || name == "." || name == "..")
        throw Error("invalid-config", "Configuration name is invalid");
    if (!path.empty()) relativeReference(path);
    if (scope == "subconfig" && !(name == "punctuation" && path.starts_with("punctuationmap/") && path.substr(15).find('/') == std::string::npos))
        throw Error("invalid-config", "This subconfiguration is not an editable native configuration");
    const auto &actual = controller_.configuration(scope, name, path);
    if (!write) {
        const auto tree = FcitxController::mergeConfigDesc(actual);
        return {{"cfg", rawConfigJson(*tree.get("cfg"))}, {"desc", rawConfigJson(*tree.get("desc"))}};
    }
    const auto cfg = rawConfig(payload.at("cfg"));
    if (scope == "global") {
        fcitx::RawConfig current;
        actual.save(current);
        for (const auto field : {"Behavior/EnabledAddons", "Behavior/DisabledAddons"}) {
            const auto requested = cfg.get(field);
            const auto existing = current.get(field);
            if (requested && (!existing || *requested != *existing))
                throw Error("invalid-config", "Addon loading is controlled by the private runtime");
        }
    }
    checkResourceReferences(cfg, scope, name);
    // Only the explicitly selected scope is saved, never Instance::save().
    if (scope == "global") controller_.setGlobalConfig(cfg);
    else if (scope == "addon") controller_.setAddonConfig(name, cfg);
    else if (scope == "input-method") controller_.setInputMethodConfig(name, cfg);
    else controller_.setAddonSubConfig(name, path, cfg);
    if (saveFailed_) throw Error("io-error", "Native configuration save failed", true);
    return persistedConfiguration(scope, name, path);
}

Json Helper::persistedConfiguration(const std::string &scope, const std::string &name, const std::string &path) try {
    fs::path expected;
    bool table = false;
    std::optional<std::string> savedPunctuationMap;
    if (scope == "global") expected = paths_.config / "config";
    else if (scope == "addon") expected = paths_.config / "conf" / (name + ".conf");
    else if (scope == "input-method") {
        const auto entry = controller_.instance().inputMethodManager().entry(name);
        table = entry->addon() == "table";
        expected = table ? paths_.config / "table" / (name + ".conf") : paths_.config / "conf" / (entry->addon() + ".conf");
    } else {
        const auto language = path.substr(std::string("punctuationmap/").size());
        expected = paths_.config / "punctuation" / ("punc.mb." + language + ".conf");
        const auto map = paths_.data / "punctuation" / ("punc.mb." + language);
        if (std::find(commandSaves_.begin(), commandSaves_.end(), map.lexically_normal()) == commandSaves_.end())
            throw Error("io-error", "Native punctuation map did not report a completed save", true);
        std::ifstream persistedMap(map, std::ios::binary);
        if (!persistedMap) throw Error("io-error", "Saved native punctuation map cannot be read", true);
        std::ostringstream bytes;
        bytes << persistedMap.rdbuf();
        if (persistedMap.bad()) throw Error("io-error", "Saved native punctuation map could not be read completely", true);
        savedPunctuationMap = bytes.str();
    }
    expected = expected.lexically_normal();
    if (std::find(commandSaves_.begin(), commandSaves_.end(), expected) == commandSaves_.end())
        throw Error("io-error", "Native setter did not report a completed save for this scope", true);
    auto disk = checkedIni(expected);
    const auto &actual = controller_.configuration(scope, name, path);
    auto canonical = actual.clone();
    if (table) {
        const auto subtree = disk.get("Table");
        if (!subtree) throw Error("io-error", "Saved table configuration is missing its native scope", true);
        canonical->load(*subtree);
    } else canonical->load(disk);
    const auto tree = FcitxController::mergeConfigDesc(*canonical);
    if (savedPunctuationMap) {
        std::string canonicalMap;
        if (const auto entries = tree.get("cfg/Entries")) {
            for (const auto &index : entries->subItems()) {
                const auto entry = entries->get(index);
                const auto key = entry->get("Key");
                const auto mapping = entry->get("Mapping");
                const auto alternate = entry->get("AltMapping");
                if (!key || !mapping) throw Error("io-error", "Canonical punctuation entry is incomplete", true);
                canonicalMap += key->value() + " " + mapping->value();
                if (alternate && !alternate->value().empty()) canonicalMap += " " + alternate->value();
                canonicalMap += '\n';
            }
        }
        if (canonicalMap != *savedPunctuationMap)
            throw Error("io-error", "Saved native punctuation map differs from the persisted configuration", true);
    }
    return {{"cfg", rawConfigJson(*tree.get("cfg"))}, {"desc", rawConfigJson(*tree.get("desc"))}};
}
catch (const Error &error) {
    if (error.code == "io-error") throw;
    throw Error("io-error", "Saved native configuration could not be read back canonically", true);
} catch (...) {
    throw Error("io-error", "Saved native configuration failed canonical validation", true);
}
void Helper::verifyProfileSave() try {
    const auto profile = (paths_.config / "profile").lexically_normal();
    if (saveFailed_ || std::find(commandSaves_.begin(), commandSaves_.end(), profile) == commandSaves_.end())
        throw Error("io-error", "Native profile did not report a completed save", true);
    const auto disk = checkedIni(profile);
    const auto selected = disk.get("Kons/CurrentInputMethod");
    if (!selected || selected->value() != controller_.currentInputMethod())
        throw Error("io-error", "Persisted input-method selection did not match the requested choice", true);
    const auto groups = disk.get("Groups");
    if (!groups) throw Error("io-error", "Persisted input-method profile has no groups", true);
    const auto groupName = controller_.instance().inputMethodManager().currentGroup().name();
    std::vector<std::string> persisted;
    for (const auto &child : groups->subItems()) {
        const auto group = groups->get(child);
        const auto name = group->get("Name");
        if (!name || name->value() != groupName) continue;
        const auto items = group->get("Items");
        if (items) for (const auto &index : items->subItems()) {
            const auto item = items->get(index + "/Name");
            if (item) persisted.push_back(item->value());
        }
    }
    std::vector<std::string> enabled;
    for (const auto entry : controller_.listInputMethods()) enabled.push_back(entry->uniqueName());
    if (persisted != enabled) throw Error("io-error", "Persisted enabled input methods did not match the requested order", true);
}
catch (const Error &error) {
    if (error.code == "io-error") throw;
    throw Error("io-error", "Saved native profile could not be read back", true);
} catch (...) {
    throw Error("io-error", "Saved native profile failed canonical validation", true);
}

int helperMain(int argc, char **argv) noexcept {
    ::signal(SIGPIPE, SIG_IGN);
    try {
        Helper helper(RuntimePaths::prepare(argc, argv));
        return helper.run();
    } catch (const Error &error) {
        terminalFailure(error.code, error.what());
        std::cerr << "kons-fcitx5: private input-method startup failed\n";
    } catch (const fcitx::ConfigValidationError &) {
        terminalFailure("invalid-config", "Native configuration validation failed");
        std::cerr << "kons-fcitx5: invalid private input-method configuration\n";
    } catch (...) {
        terminalFailure("unavailable", "Private input-method initialization failed");
        std::cerr << "kons-fcitx5: private input-method initialization failed\n";
    }
    return 1;
}
} // namespace kons
