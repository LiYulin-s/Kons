// SPDX-License-Identifier: GPL-3.0-or-later
#include "KonsProtocol.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <climits>
#include <fstream>
#include <limits>
#include <unordered_set>
#include <vector>
#include <sstream>
#include <fcitx-config/iniparser.h>

namespace kons {

uint64_t id(const Json &value) {
    if ((!value.is_number_integer() && !value.is_number_unsigned()) ||
        (value.is_number_integer() && !value.is_number_unsigned() && value.get<int64_t>() < 0) ||
        (value.is_number_unsigned() && value.get<uint64_t>() > static_cast<uint64_t>(INT64_MAX)))
        throw Error("invalid-message", "ID is outside the nonnegative signed 64-bit range", true);
    return value.get<uint64_t>();
}
int nativeIndex(const Json &value) {
    const auto result = id(value);
    if (result > static_cast<uint64_t>(INT_MAX - 16))
        throw Error("invalid-message", "Index exceeds the native candidate range");
    return static_cast<int>(result);
}

size_t scalarOffset(std::string_view text, size_t byteOffset) {
    if (byteOffset > text.size()) throw Error("invalid-message", "UTF-8 offset is outside the text");
    size_t count = 0;
    for (size_t position = 0; position < text.size();) {
        const auto first = static_cast<unsigned char>(text[position]);
        size_t length;
        uint32_t scalar;
        if (first <= 0x7f) { length = 1; scalar = first; }
        else if (first >= 0xc2 && first <= 0xdf) { length = 2; scalar = first & 0x1f; }
        else if (first >= 0xe0 && first <= 0xef) { length = 3; scalar = first & 0x0f; }
        else if (first >= 0xf0 && first <= 0xf4) { length = 4; scalar = first & 0x07; }
        else throw Error("invalid-message", "Invalid UTF-8", true);
        if (position + length > text.size()) throw Error("invalid-message", "Truncated UTF-8", true);
        for (size_t index = 1; index < length; ++index) {
            const auto next = static_cast<unsigned char>(text[position + index]);
            if ((next & 0xc0) != 0x80) throw Error("invalid-message", "Invalid UTF-8 continuation", true);
            scalar = (scalar << 6) | (next & 0x3f);
        }
        if ((length == 2 && scalar < 0x80) || (length == 3 && scalar < 0x800) ||
            (length == 4 && scalar < 0x10000) || scalar > 0x10ffff || (scalar >= 0xd800 && scalar <= 0xdfff))
            throw Error("invalid-message", "Invalid Unicode scalar", true);
        if (position == byteOffset) return count;
        if (position < byteOffset && position + length > byteOffset)
            throw Error("invalid-message", "UTF-8 offset splits a scalar");
        position += length;
        ++count;
    }
    return count;
}
size_t scalarCount(std::string_view text) { return scalarOffset(text, text.size()); }

Protocol::Protocol(const std::filesystem::path &schemaPath) {
    std::ifstream stream(schemaPath, std::ios::binary);
    if (!stream) throw Error("unavailable", "Private protocol schema is missing");
    schema_ = Json::parse(stream);
    for (const auto &variant : schema_.at("oneOf")) {
        const auto &properties = variant.at("properties");
        if (properties.at("kind").at("const") == "request")
            requests_.emplace(properties.at("type").at("const").get<std::string>(), &variant);
    }
}

Json Protocol::parse(std::string_view bytes) const {
    std::vector<std::unordered_set<std::string>> keys;
    auto callback = [&keys](int depth, Json::parse_event_t event, Json &value) {
        if (depth > 64) throw Error("invalid-message", "JSON nesting exceeds 64", true);
        if (event == Json::parse_event_t::object_start) keys.emplace_back();
        else if (event == Json::parse_event_t::object_end) keys.pop_back();
        else if (event == Json::parse_event_t::key && !keys.back().insert(value.get<std::string>()).second)
            throw Error("invalid-message", "Duplicate JSON object member", true);
        return true;
    };
    try { return Json::parse(bytes.begin(), bytes.end(), callback, true, false); }
    catch (const Json::exception &) { throw Error("invalid-message", "Invalid JSON frame", true); }
}

bool Protocol::matches(const Json &value, const Json &rule, unsigned depth) const {
    if (depth > 128) return false;
    if (rule.contains("$ref")) {
        const auto reference = rule.at("$ref").get<std::string>();
        if (!reference.starts_with("#/")) return false;
        return matches(value, schema_.at(Json::json_pointer(reference.substr(1))), depth + 1);
    }
    for (const auto keyword : {"oneOf", "anyOf"}) {
        if (!rule.contains(keyword)) continue;
        size_t count = 0;
        for (const auto &variant : rule.at(keyword)) if (matches(value, variant, depth + 1)) ++count;
        if (count == 0 || (std::string_view(keyword) == "oneOf" && count != 1)) return false;
    }
    if (rule.contains("const") && value != rule.at("const")) return false;
    if (rule.contains("enum")) {
        const auto &choices = rule.at("enum");
        if (std::find(choices.begin(), choices.end(), value) == choices.end()) return false;
    }
    if (rule.contains("type")) {
        const auto type = rule.at("type").get<std::string>();
        if (type == "object" && !value.is_object()) return false;
        if (type == "array" && !value.is_array()) return false;
        if (type == "string" && !value.is_string()) return false;
        if (type == "boolean" && !value.is_boolean()) return false;
        if (type == "integer" && !value.is_number_integer()) return false;
        if (type == "number" && (!value.is_number() || !std::isfinite(value.get<double>()))) return false;
        if (type == "null" && !value.is_null()) return false;
    }
    if (value.is_object()) {
        if (rule.contains("required")) {
            for (const auto &key : rule.at("required")) if (!value.contains(key.get<std::string>())) return false;
        }
        for (auto iterator = value.begin(); iterator != value.end(); ++iterator) {
            const auto properties = rule.find("properties");
            if (properties != rule.end() && properties->contains(iterator.key())) {
                if (!matches(iterator.value(), properties->at(iterator.key()), depth + 1)) return false;
            } else if (rule.contains("additionalProperties") && rule.at("additionalProperties") == false) return false;
        }
    }
    if (value.is_array()) {
        if (rule.contains("minItems") && value.size() < rule.at("minItems").get<size_t>()) return false;
        if (rule.contains("maxItems") && value.size() > rule.at("maxItems").get<size_t>()) return false;
        std::unordered_set<std::string> unique;
        for (const auto &item : value) {
            if (rule.contains("items") && !matches(item, rule.at("items"), depth + 1)) return false;
            if (rule.value("uniqueItems", false) && !unique.insert(item.dump()).second) return false;
        }
    }
    if (value.is_number()) {
        const long double number = value.is_number_unsigned() ? static_cast<long double>(value.get<uint64_t>())
            : value.is_number_integer() ? static_cast<long double>(value.get<int64_t>()) : static_cast<long double>(value.get<double>());
        if (rule.contains("minimum") && number < rule.at("minimum").get<long double>()) return false;
        if (rule.contains("maximum") && number > rule.at("maximum").get<long double>()) return false;
    }
    return true;
}

void Protocol::validateRequest(const Json &frame) const {
    if (!frame.is_object()) throw Error("invalid-message", "Envelope must be an object", true);
    if (!frame.contains("version") || frame.at("version") != 1)
        throw Error("unsupported-version", "Only protocol version 1 is supported", true);
    if (!frame.contains("type") || !frame.at("type").is_string())
        throw Error("invalid-message", "Request type is missing", true);
    const auto found = requests_.find(frame.at("type").get<std::string>());
    if (found == requests_.end() || !matches(frame, *found->second))
        throw Error("invalid-message", "Request does not match the protocol schema", true);
}

std::string Protocol::frame(const Json &message) {
    const auto body = message.dump(-1, ' ', false, Json::error_handler_t::strict);
    if (body.empty() || body.size() > MaximumFrame) throw Error("unavailable", "Outbound frame exceeds protocol limit", true);
    const uint32_t length = static_cast<uint32_t>(body.size());
    std::string result(4, '\0');
    result[0] = static_cast<char>(length >> 24);
    result[1] = static_cast<char>(length >> 16);
    result[2] = static_cast<char>(length >> 8);
    result[3] = static_cast<char>(length);
    result += body;
    return result;
}

Json rawConfigJson(const fcitx::RawConfig &config) {
    Json children = nullptr;
    if (config.hasSubItems()) {
        children = Json::array();
        for (const auto &name : config.subItems()) children.push_back(rawConfigJson(*config.get(name)));
    }
    return {{"name", config.name()}, {"value", config.value()}, {"comment", config.comment()}, {"subItems", std::move(children)}};
}
namespace {
void fillRaw(fcitx::RawConfig &node, const Json &json) {
    node.setValue(json.at("value").get<std::string>());
    node.setComment(json.at("comment").get<std::string>());
    if (node.value().find('\0') != std::string::npos || node.comment().find('\0') != std::string::npos)
        throw Error("invalid-config", "Configuration strings may not contain NUL");
    if (json.at("subItems").is_null()) return;
    std::unordered_set<std::string> names;
    for (const auto &child : json.at("subItems")) {
        const auto name = child.at("name").get<std::string>();
        if (name.empty() || name.find_first_of("/\r\n") != std::string::npos ||
            name.find('\0') != std::string::npos || !names.insert(name).second)
            throw Error("invalid-config", "Configuration child name is invalid or duplicated");
        fillRaw(*node.get(name, true), child);
    }
}
} // namespace
fcitx::RawConfig rawConfig(const Json &json) {
    fcitx::RawConfig result;
    fillRaw(result, json);
    std::ostringstream encoded;
    if (!fcitx::writeAsIni(result, encoded))
        throw Error("invalid-config", "Configuration cannot be represented by the native INI writer");
    std::istringstream input(encoded.str());
    fcitx::RawConfig decoded;
    if (!fcitx::readFromIniChecked(decoded, input) || decoded != result)
        throw Error("invalid-config", "Configuration does not round-trip through the native INI format");
    return result;
}
Json errorPayload(std::string_view code, std::string_view message) {
    return {{"error", {{"code", code}, {"message", message}}}};
}
} // namespace kons
