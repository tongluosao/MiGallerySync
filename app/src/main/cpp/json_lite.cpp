#include "json_lite.h"

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace mgs::json {
namespace {

constexpr int kMaxDepth = 32;
constexpr size_t kMaxString = 64 * 1024;

class Parser {
public:
    Parser(const char* text, size_t len, char* err, size_t errlen)
        : begin_(text), p_(text), end_(text + len), err_(err), errlen_(errlen) {}

    bool parse_document(Value* out) {
        skip_ws();
        if (!parse_value(out, 0)) return false;
        skip_ws();
        if (p_ != end_) return fail("trailing characters");
        return true;
    }

private:
    bool fail(const char* msg) {
        if (err_ && errlen_) snprintf(err_, errlen_, "%s at offset %zu", msg, static_cast<size_t>(p_ - begin_));
        return false;
    }
    bool failmsg(const char* msg) {
        if (err_ && errlen_) snprintf(err_, errlen_, "%s", msg);
        return false;
    }

    void skip_ws() {
        while (p_ < end_ && (*p_ == ' ' || *p_ == '\t' || *p_ == '\n' || *p_ == '\r')) ++p_;
    }

    bool consume(char c) {
        if (p_ < end_ && *p_ == c) {
            ++p_;
            return true;
        }
        return false;
    }

    bool parse_value(Value* out, int depth) {
        if (depth > kMaxDepth) return failmsg("nesting too deep");
        skip_ws();
        if (p_ >= end_) return fail("unexpected end");
        switch (*p_) {
            case '{': return parse_object(out, depth);
            case '[': return parse_array(out, depth);
            case '"': {
                out->type = Value::Type::String;
                return parse_string(&out->str);
            }
            case 't':
                if (end_ - p_ >= 4 && memcmp(p_, "true", 4) == 0) {
                    p_ += 4;
                    out->type = Value::Type::Bool;
                    out->boolean = true;
                    return true;
                }
                return fail("bad literal");
            case 'f':
                if (end_ - p_ >= 5 && memcmp(p_, "false", 5) == 0) {
                    p_ += 5;
                    out->type = Value::Type::Bool;
                    out->boolean = false;
                    return true;
                }
                return fail("bad literal");
            case 'n':
                if (end_ - p_ >= 4 && memcmp(p_, "null", 4) == 0) {
                    p_ += 4;
                    out->type = Value::Type::Null;
                    return true;
                }
                return fail("bad literal");
            default: return parse_number(out);
        }
    }

    bool parse_object(Value* out, int depth) {
        out->type = Value::Type::Object;
        ++p_;  // '{'
        skip_ws();
        if (consume('}')) return true;
        while (true) {
            skip_ws();
            std::string key;
            if (!parse_string(&key)) return false;
            skip_ws();
            if (!consume(':')) return fail("expected ':'");
            Value child;
            if (!parse_value(&child, depth + 1)) return false;
            out->object.emplace_back(std::move(key), std::move(child));
            skip_ws();
            if (consume('}')) return true;
            if (!consume(',')) return fail("expected ',' or '}'");
        }
    }

    bool parse_array(Value* out, int depth) {
        out->type = Value::Type::Array;
        ++p_;  // '['
        skip_ws();
        if (consume(']')) return true;
        while (true) {
            Value child;
            if (!parse_value(&child, depth + 1)) return false;
            out->array.push_back(std::move(child));
            skip_ws();
            if (consume(']')) return true;
            if (!consume(',')) return fail("expected ',' or ']'");
        }
    }

    static void append_utf8(std::string* s, uint32_t cp) {
        if (cp <= 0x7f) {
            s->push_back(static_cast<char>(cp));
        } else if (cp <= 0x7ff) {
            s->push_back(static_cast<char>(0xc0 | (cp >> 6)));
            s->push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else if (cp <= 0xffff) {
            s->push_back(static_cast<char>(0xe0 | (cp >> 12)));
            s->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            s->push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        } else {
            s->push_back(static_cast<char>(0xf0 | (cp >> 18)));
            s->push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3f)));
            s->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3f)));
            s->push_back(static_cast<char>(0x80 | (cp & 0x3f)));
        }
    }

    bool parse_hex4(uint32_t* out) {
        if (end_ - p_ < 4) return fail("short \\u escape");
        uint32_t v = 0;
        for (int i = 0; i < 4; ++i) {
            char c = p_[i];
            v <<= 4;
            if (c >= '0' && c <= '9') v |= static_cast<uint32_t>(c - '0');
            else if (c >= 'a' && c <= 'f') v |= static_cast<uint32_t>(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') v |= static_cast<uint32_t>(c - 'A' + 10);
            else return fail("bad \\u escape");
        }
        p_ += 4;
        *out = v;
        return true;
    }

    bool parse_string(std::string* out) {
        if (!consume('"')) return fail("expected string");
        out->clear();
        while (p_ < end_) {
            unsigned char c = static_cast<unsigned char>(*p_);
            if (c == '"') {
                ++p_;
                return true;
            }
            if (c == '\\') {
                ++p_;
                if (p_ >= end_) return fail("unterminated escape");
                char e = *p_++;
                switch (e) {
                    case '"': out->push_back('"'); break;
                    case '\\': out->push_back('\\'); break;
                    case '/': out->push_back('/'); break;
                    case 'b': out->push_back('\b'); break;
                    case 'f': out->push_back('\f'); break;
                    case 'n': out->push_back('\n'); break;
                    case 'r': out->push_back('\r'); break;
                    case 't': out->push_back('\t'); break;
                    case 'u': {
                        uint32_t cp = 0;
                        if (!parse_hex4(&cp)) return false;
                        if (cp >= 0xd800 && cp <= 0xdbff) {
                            if (end_ - p_ < 6 || p_[0] != '\\' || p_[1] != 'u') return fail("lone surrogate");
                            p_ += 2;
                            uint32_t low = 0;
                            if (!parse_hex4(&low)) return false;
                            if (low < 0xdc00 || low > 0xdfff) return fail("bad surrogate pair");
                            cp = 0x10000 + ((cp - 0xd800) << 10) + (low - 0xdc00);
                        } else if (cp >= 0xdc00 && cp <= 0xdfff) {
                            return fail("lone surrogate");
                        }
                        append_utf8(out, cp);
                        break;
                    }
                    default: return fail("bad escape");
                }
                if (out->size() > kMaxString) return failmsg("string too long");
                continue;
            }
            if (c < 0x20) return fail("control character in string");
            out->push_back(static_cast<char>(c));
            ++p_;
            if (out->size() > kMaxString) return failmsg("string too long");
        }
        return fail("unterminated string");
    }

    bool parse_number(Value* out) {
        const char* start = p_;
        if (p_ < end_ && (*p_ == '-' || *p_ == '+')) ++p_;
        bool digits = false;
        while (p_ < end_ && *p_ >= '0' && *p_ <= '9') {
            ++p_;
            digits = true;
        }
        if (p_ < end_ && *p_ == '.') {
            ++p_;
            while (p_ < end_ && *p_ >= '0' && *p_ <= '9') {
                ++p_;
                digits = true;
            }
        }
        if (digits && p_ < end_ && (*p_ == 'e' || *p_ == 'E')) {
            ++p_;
            if (p_ < end_ && (*p_ == '-' || *p_ == '+')) ++p_;
            while (p_ < end_ && *p_ >= '0' && *p_ <= '9') ++p_;
        }
        if (!digits) return fail("invalid number");
        char buf[64];
        size_t n = static_cast<size_t>(p_ - start);
        if (n >= sizeof(buf)) return failmsg("number too long");
        memcpy(buf, start, n);
        buf[n] = 0;
        char* endp = nullptr;
        errno = 0;
        double v = strtod(buf, &endp);
        if (errno != 0 || !endp || *endp != 0) return fail("invalid number");
        out->type = Value::Type::Number;
        out->number = v;
        return true;
    }

    const char* begin_ = p_;
    const char* p_;
    const char* end_;
    char* err_;
    size_t errlen_;
};

}  // namespace

const Value* Value::find(const char* key) const {
    if (type != Type::Object || !key) return nullptr;
    for (const auto& kv : object) {
        if (kv.first == key) return &kv.second;
    }
    return nullptr;
}

bool parse(const char* text, size_t len, Value* out, char* err, size_t errlen) {
    if (!text || !out) {
        if (err && errlen) snprintf(err, errlen, "bad arguments");
        return false;
    }
    try {
        Parser parser(text, len, err, errlen);
        Value value;
        if (!parser.parse_document(&value)) return false;
        *out = std::move(value);
        return true;
    } catch (...) {
        if (err && errlen) snprintf(err, errlen, "out of memory");
        return false;
    }
}

bool parse_file(const char* path, size_t max_bytes, Value* out, char* err, size_t errlen) {
    FILE* f = fopen(path, "rb");
    if (!f) {
        if (err && errlen) snprintf(err, errlen, "open failed: %s", strerror(errno));
        return false;
    }
    std::string text;
    char buf[4096];
    while (text.size() < max_bytes) {
        size_t want = max_bytes - text.size();
        if (want > sizeof(buf)) want = sizeof(buf);
        size_t n = fread(buf, 1, want, f);
        if (n == 0) break;
        text.append(buf, n);
    }
    bool too_big = text.size() >= max_bytes;
    fclose(f);
    if (too_big) {
        if (err && errlen) snprintf(err, errlen, "file larger than %zu bytes", max_bytes);
        return false;
    }
    return parse(text.data(), text.size(), out, err, errlen);
}

}  // namespace mgs::json
