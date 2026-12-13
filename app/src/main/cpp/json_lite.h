// Tiny JSON reader for the engine config. Only what the config needs:
// objects, arrays, strings, numbers, booleans and null, with bounded depth.
#pragma once

#include <cstddef>
#include <string>
#include <utility>
#include <vector>

namespace mgs::json {

struct Value {
    enum class Type { Null, Bool, Number, String, Array, Object };

    Type type = Type::Null;
    bool boolean = false;
    double number = 0.0;
    std::string str;
    std::vector<Value> array;
    std::vector<std::pair<std::string, Value>> object;

    bool is_object() const { return type == Type::Object; }
    bool is_array() const { return type == Type::Array; }
    bool is_string() const { return type == Type::String; }
    bool is_number() const { return type == Type::Number; }
    bool is_bool() const { return type == Type::Bool; }

    // Returns nullptr when this is not an object or the key is absent.
    const Value* find(const char* key) const;
};

// Parses exactly one JSON value; trailing non-space input is an error.
bool parse(const char* text, size_t len, Value* out, char* err, size_t errlen);

// Reads at most max_bytes from path and parses it.
bool parse_file(const char* path, size_t max_bytes, Value* out, char* err, size_t errlen);

}  // namespace mgs::json
