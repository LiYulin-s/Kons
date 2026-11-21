// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>
#include <filesystem>
#include <stdexcept>
#include <string>
#include <string_view>
#include <unordered_map>
#include <nlohmann/json.hpp>
#include <fcitx-config/rawconfig.h>

namespace kons {
using Json = nlohmann::json;
inline constexpr size_t MaximumFrame = 1048576;
inline constexpr std::string_view AndroidSourcePin = "eb5b50216e70484a009933d9519db76005f1faf3";

class Error : public std::runtime_error {
public:
    Error(std::string code, std::string message, bool fatal = false)
        : std::runtime_error(std::move(message)), code(std::move(code)), fatal(fatal) {}
    const std::string code;
    const bool fatal;
};

class Protocol {
public:
    explicit Protocol(const std::filesystem::path &schemaPath);
    Json parse(std::string_view bytes) const;
    void validateRequest(const Json &frame) const;
    static std::string frame(const Json &message);
private:
    bool matches(const Json &value, const Json &schema, unsigned depth = 0) const;
    Json schema_;
    std::unordered_map<std::string, const Json *> requests_;
};

uint64_t id(const Json &value);
int nativeIndex(const Json &value);
size_t scalarOffset(std::string_view text, size_t byteOffset);
size_t scalarCount(std::string_view text);
Json rawConfigJson(const fcitx::RawConfig &config);
fcitx::RawConfig rawConfig(const Json &json);
Json errorPayload(std::string_view code, std::string_view message);
} // namespace kons
