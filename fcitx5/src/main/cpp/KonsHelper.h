// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "KonsProtocol.h"
#include "FcitxController.h"
#include <array>
#include <deque>
#include <optional>
#include <unordered_map>
#include <fcitx-utils/event.h>

namespace kons {
struct RuntimePaths {
    RuntimePaths() = default;
    RuntimePaths(const RuntimePaths &) = delete;
    RuntimePaths &operator=(const RuntimePaths &) = delete;
    RuntimePaths(RuntimePaths &&other) noexcept;
    ~RuntimePaths();
    std::filesystem::path prefix;
    std::filesystem::path config;
    std::filesystem::path data;
    std::filesystem::path cache;
    std::filesystem::path ownedRuntime;
    static RuntimePaths prepare(int argc, char **argv);
    void preflight() const;
    void ensureInitialProfile() const;
};

class Helper {
public:
    explicit Helper(RuntimePaths paths);
    ~Helper();
    int run();
private:
    struct Context {
        uint64_t generation;
        bool active = false;
        bool activated = false;
        std::optional<uint64_t> surroundingRevision = std::nullopt;
        uint64_t candidateRevision = 0;
        bool paged = true;
    };
    void startup();
    void setupCallbacks(fcitx::AddonInstance *frontend);
    void consume(const char *bytes, size_t size);
    bool readInput();
    bool writeOutput();
    void dispatch(Json request);
    Json command(const Json &request);
    Context &context(KonsContextToken token, bool requireActive = true);
    void updateContext(const Json &payload, KonsContextToken token);
    Json configuration(const Json &payload, bool write);
    void checkResourceReferences(const fcitx::RawConfig &cfg, const std::string &scope, const std::string &name);
    Json candidates(const KonsCandidates &snapshot) const;
    Json actions(const std::vector<ActionEntity> &items) const;
    Json candidateActions(const std::vector<CandidateActionEntity> &items) const;
    Json methods();
    Json persistedConfiguration(const std::string &scope, const std::string &name, const std::string &path);
    void verifyProfileSave();
    void emit(KonsContextToken token, const char *type, Json payload);
    void queue(Json frame);
    void reply(const Json &request, Json payload);
    void clearComposition(KonsContextToken token);
    void drainAndStop(int code, bool save);
    void fail(std::string_view code, std::string_view message) noexcept;
    template<typename Operation>
    void callback(Operation &&operation) noexcept {
        if (failed_ || saveFailed_) return;
        try { operation(); }
        catch (const Error &error) { fail(error.code, error.what()); }
        catch (const fcitx::ConfigValidationError &) { fail("invalid-config", "An engine rejected its native configuration"); }
        catch (...) { fail("unavailable", "An input-method callback failed"); }
    }
    static void observedSave(void *opaque, const std::filesystem::path &path, bool success) noexcept;
    bool outputDrained();

    RuntimePaths paths_;
    Protocol protocol_;
    FcitxController controller_;
    std::unique_ptr<fcitx::EventSourceIO> input_;
    std::unique_ptr<fcitx::EventSourceIO> output_;
    std::unique_ptr<fcitx::EventSource> faultDefer_;
    std::unique_ptr<fcitx::EventSourceTime> drainTimeout_;
    std::unique_ptr<fcitx::EventLoop> drainLoop_;
    std::array<unsigned char, 4> header_{};
    size_t headerSize_ = 0;
    std::string body_;
    uint32_t bodySize_ = 0;
    std::deque<std::string> outputQueue_;
    size_t outputOffset_ = 0;
    size_t queuedBytes_ = 0;
    std::unordered_map<uint64_t, Context> contexts_;
    std::optional<KonsContextToken> active_;
    const Json *request_ = nullptr;
    std::optional<Json> shutdownRequest_;
    std::vector<std::filesystem::path> commandSaves_;
    bool recordingSaves_ = false;
    bool saveFailed_ = false;
    bool hello_ = false;
    bool draining_ = false;
    bool startupComplete_ = false;
    bool failed_ = false;
    bool loopExited_ = false;
    int exitCode_ = 0;
};
int helperMain(int argc, char **argv) noexcept;
} // namespace kons
