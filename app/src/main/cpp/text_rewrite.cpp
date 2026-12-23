#include "text_rewrite.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>

namespace mgs {
namespace {

constexpr int kTextMaxRules = 16;

uint64_t load_u64(const unsigned char* p) {
    uint64_t v = 0;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

// ASCII-only case folding: bytes >= 0x80 (UTF-8 continuation bytes) compare
// exactly, so multi-byte tokens still match byte-for-byte.
bool ascii_contains_ci(const std::string& hay, const char* needle) {
    const size_t nl = std::strlen(needle);
    if (nl == 0 || hay.size() < nl) return false;
    for (size_t i = 0; i + nl <= hay.size(); ++i) {
        size_t k = 0;
        for (; k < nl; ++k) {
            unsigned char a = static_cast<unsigned char>(hay[i + k]);
            unsigned char b = static_cast<unsigned char>(needle[k]);
            if (a >= 'A' && a <= 'Z') a = static_cast<unsigned char>(a - 'A' + 'a');
            if (b >= 'A' && b <= 'Z') b = static_cast<unsigned char>(b - 'A' + 'a');
            if (a != b) break;
        }
        if (k == nl) return true;
    }
    return false;
}

// A replacement may reword, never claim that a backup/sync finished. Both
// languages are listed because the gallery's labels are Chinese while a
// community config may carry English ones. Matched case-insensitively.
const char* const kNeutralTokens[] = {
        "已备份", "已同步", "已上传", "已恢复", "已云备份", "已保存至云端",
        "备份完成", "同步完成", "云备份完成",
        "synced", "backed up", "backedup", "backup complete", "uploaded",
        "restored", "backup done",
};

}  // namespace

// ---------------------------------------------------------------------------
// std::u16string decoding

size_t u16string_size_offset(bool long_form) { return long_form ? 8 : 0; }
size_t u16string_size_width(bool long_form) { return long_form ? 8 : 1; }

void u16string_encode_size(bool long_form, uint64_t size, unsigned char* out) {
    if (!out) return;
    if (long_form) {
        // The low bit of the first word is __is_long_ and stays 1; __cap_ keeps
        // its existing value, so only the size word is written here.
        std::memcpy(out, &size, sizeof(size));
    } else {
        out[0] = static_cast<unsigned char>((size & 0x7f) << 1);  // is_long_ = 0
    }
}

bool u16string_layout(const unsigned char* obj, size_t obj_len, uintptr_t obj_addr,
                      U16Layout* out) {
    if (!obj || !out || obj_len < kTextObjBytes) return false;
    U16Layout layout;
    const uint64_t word0 = load_u64(obj);
    layout.long_form = (word0 & 1u) != 0;
    if (layout.long_form) {
        layout.cap = word0 >> 1;
        layout.size = load_u64(obj + 8);
        layout.data = static_cast<uintptr_t>(load_u64(obj + 16));
        if (layout.cap > (1ull << 32)) return false;  // absurd capacity: misdecode
        if (layout.size > layout.cap) return false;
        if (layout.data == 0 || (layout.data & 1u) != 0) return false;
    } else {
        layout.size = static_cast<uint64_t>(obj[0] >> 1);
        layout.cap = kTextShortMax;
        layout.data = obj_addr + 2;
        // A short-form string can never hold 11 or more units (__min_cap); such
        // a header is a misdecode, not a long string.
        if (layout.size > kTextShortMax) return false;
    }
    *out = layout;
    return true;
}

// ---------------------------------------------------------------------------
// UTF-8 <-> UTF-16

bool text_utf8_to_utf16(const std::string& in, std::vector<char16_t>* out, size_t max_chars) {
    if (!out) return false;
    out->clear();
    const size_t limit = in.size() < max_chars ? in.size() : max_chars;
    out->reserve(limit);
    size_t i = 0;
    while (i < in.size()) {
        const unsigned char c = static_cast<unsigned char>(in[i]);
        uint32_t cp = 0;
        size_t len = 0;
        if (c < 0x80) {
            cp = c;
            len = 1;
        } else if ((c & 0xE0) == 0xC0) {
            cp = c & 0x1F;
            len = 2;
        } else if ((c & 0xF0) == 0xE0) {
            cp = c & 0x0F;
            len = 3;
        } else if ((c & 0xF8) == 0xF0) {
            cp = c & 0x07;
            len = 4;
        } else {
            return false;
        }
        if (i + len > in.size()) return false;
        for (size_t k = 1; k < len; ++k) {
            const unsigned char cc = static_cast<unsigned char>(in[i + k]);
            if ((cc & 0xC0) != 0x80) return false;
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (len == 2 && cp < 0x80) return false;         // overlong
        if (len == 3 && cp < 0x800) return false;        // overlong
        if (len == 4 && cp < 0x10000) return false;      // overlong
        if (cp >= 0xD800 && cp <= 0xDFFF) return false;  // lone surrogate
        if (cp > 0x10FFFF) return false;
        if (cp == 0) return false;  // an embedded NUL would truncate the text
        if (cp >= 0x10000) {
            if (out->size() + 2 > max_chars) return false;
            cp -= 0x10000;
            out->push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
            out->push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
        } else {
            if (out->size() + 1 > max_chars) return false;
            out->push_back(static_cast<char16_t>(cp));
        }
        i += len;
    }
    return true;
}

bool text_utf16_to_utf8(const char16_t* in, size_t len, std::string* out) {
    if (!in || !out) return false;
    out->clear();
    out->reserve(len);
    for (size_t i = 0; i < len; ++i) {
        uint32_t cp = in[i];
        if (cp >= 0xD800 && cp <= 0xDBFF) {
            if (i + 1 >= len) return false;
            const uint32_t lo = in[i + 1];
            if (lo < 0xDC00 || lo > 0xDFFF) return false;
            cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
            ++i;
        } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
            return false;
        }
        if (cp < 0x80) {
            out->push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out->push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out->push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out->push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out->push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out->push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out->push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    return true;
}

// ---------------------------------------------------------------------------
// Neutral-wording red line

size_t text_neutral_token_count() {
    return sizeof(kNeutralTokens) / sizeof(kNeutralTokens[0]);
}

const char* text_neutral_token(size_t index) {
    if (index >= text_neutral_token_count()) return nullptr;
    return kNeutralTokens[index];
}

const char* text_non_neutral_token(const std::string& replacement_utf8) {
    for (const char* token : kNeutralTokens) {
        if (ascii_contains_ci(replacement_utf8, token)) return token;
    }
    return nullptr;
}

bool text_replacement_is_neutral(const std::string& replacement_utf8) {
    return text_non_neutral_token(replacement_utf8) == nullptr;
}

size_t text_compile_rules(const std::vector<TextRuleConfig>& in, std::vector<TextRule>* out,
                          TextCompileStats* stats) {
    TextCompileStats local;
    TextCompileStats* st = stats ? stats : &local;
    *st = TextCompileStats{};
    if (!out) return 0;
    out->clear();
    for (const TextRuleConfig& cfg : in) {
        if (out->size() >= static_cast<size_t>(kTextMaxRules)) {
            st->dropped_overflow++;
            continue;
        }
        if (cfg.match.empty()) {
            st->dropped_empty++;
            continue;
        }
        if (cfg.caller.size() > 32) {
            st->dropped_overflow++;
            continue;
        }
        if (!text_replacement_is_neutral(cfg.replace)) {
            st->dropped_non_neutral++;
            continue;
        }
        TextRule rule;
        // Convert with a generous cap first so "too long" and "bad UTF-8" are
        // reported separately instead of collapsing into one counter.
        if (!text_utf8_to_utf16(cfg.match, &rule.match, 1024)) {
            st->dropped_bad_utf8++;
            continue;
        }
        if (rule.match.size() > kTextMaxMatchChars) {
            st->dropped_too_long++;
            continue;
        }
        if (!text_utf8_to_utf16(cfg.replace, &rule.replace, 1024)) {
            st->dropped_bad_utf8++;
            continue;
        }
        if (rule.replace.size() > kTextMaxReplaceChars) {
            st->dropped_too_long++;
            continue;
        }
        rule.caller = cfg.caller;
        out->push_back(std::move(rule));
        st->accepted++;
    }
    return out->size();
}

// ---------------------------------------------------------------------------
// Planning

TextPlan text_plan_rewrite(const char16_t* text, size_t len, uint64_t cap,
                           const TextRule* rules, size_t rule_count, const char* caller) {
    TextPlan plan;
    plan.old_len = len;
    if (!text || !rules || rule_count == 0 || len == 0) return plan;
    for (size_t r = 0; r < rule_count; ++r) {
        const TextRule& rule = rules[r];
        if (!rule.caller.empty()) {
            if (!caller || rule.caller != caller) continue;
        }
        if (rule.match.empty() || rule.match.size() > len) continue;
        const char16_t* hit = std::search(text, text + len, rule.match.begin(), rule.match.end());
        if (hit == text + len) continue;
        plan.applies = true;
        plan.rule = static_cast<int>(r);
        plan.match_off = static_cast<size_t>(hit - text);
        plan.match_len = rule.match.size();
        plan.replace_len = rule.replace.size();
        plan.new_len = len - plan.match_len + plan.replace_len;
        plan.fits = plan.new_len <= cap;
        break;
    }
    return plan;
}

// ---------------------------------------------------------------------------
// Sampling ring

void text_ring_reset(TextSampleRing* ring) {
    if (!ring) return;
    for (int i = 0; i < kTextSampleCap; ++i) {
        ring->ready[i].store(0, std::memory_order_relaxed);
        ring->slots[i] = TextSampleRecord{};
    }
    ring->claimed.store(0, std::memory_order_relaxed);
    ring->flushed.store(0, std::memory_order_relaxed);
}

size_t text_format_sample(const TextSampleRecord& rec, char* out, size_t cap) {
    if (!out || cap < 64) return 0;
    static const char* kHex = "0123456789abcdef";
    char hex[kTextSamplePrefixBytes * 2 + 1];
    size_t bytes = rec.prefix_bytes;
    if (bytes > kTextSamplePrefixBytes) bytes = kTextSamplePrefixBytes;
    for (size_t i = 0; i < bytes; ++i) {
        hex[i * 2] = kHex[rec.prefix[i] >> 4];
        hex[i * 2 + 1] = kHex[rec.prefix[i] & 0x0f];
    }
    hex[bytes * 2] = 0;
    const int n = std::snprintf(
            out, cap,
            "p25_sample seq=%llu caller=0x%llx self=0x%llx vptr=0x%llx impl=0x%llx "
            "impl_vptr=0x%llx len=%u long=%u hex=%s",
            static_cast<unsigned long long>(rec.seq), static_cast<unsigned long long>(rec.caller),
            static_cast<unsigned long long>(rec.self), static_cast<unsigned long long>(rec.vptr),
            static_cast<unsigned long long>(rec.impl), static_cast<unsigned long long>(rec.impl_vptr),
            rec.len, static_cast<unsigned>(rec.long_form), hex);
    if (n < 0 || static_cast<size_t>(n) >= cap) return 0;
    return static_cast<size_t>(n);
}

// ---------------------------------------------------------------------------
// Observation

uint64_t text_now_ms() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
            duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

TextOutcome text_observe(uintptr_t self, uintptr_t builder, uintptr_t caller_addr,
                         const char* caller, TextObserver& obs) {
    TextOutcome out;
    if (!obs.mode || !obs.counters || !obs.read) return out;
    const int mode = obs.mode->load(std::memory_order_relaxed);
    if (mode == kTextModeOff) return out;
    obs.counters->calls.fetch_add(1, std::memory_order_relaxed);

    if (mode == kTextModeDryRun) {
        if (!obs.ring) return out;
        if (obs.ring->claimed.load(std::memory_order_relaxed) >= obs.sample_limit) {
            out.action = TextAction::Throttled;
            return out;
        }
        if (obs.last_sample_ms && obs.rate_ms > 0) {
            int64_t last = obs.last_sample_ms->load(std::memory_order_relaxed);
            const int64_t now = static_cast<int64_t>(text_now_ms());
            if (now - last < static_cast<int64_t>(obs.rate_ms)) {
                out.action = TextAction::Throttled;
                return out;
            }
            if (!obs.last_sample_ms->compare_exchange_strong(last, now)) {
                out.action = TextAction::Throttled;
                return out;
            }
        }
    }

    unsigned char rep[kTextObjBytes];
    if (!obs.read(obs.read_ctx, self, rep, sizeof(rep))) {
        obs.counters->unreadable.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedUnreadable;
        return out;
    }
    U16Layout layout;
    if (!u16string_layout(rep, sizeof(rep), self, &layout)) {
        obs.counters->unreadable.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedUnreadable;
        return out;
    }
    out.len = static_cast<size_t>(layout.size);
    out.data = layout.data;
    if (layout.size > kTextMaxChars) {
        obs.counters->skipped.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedTooLong;
        return out;
    }
    char16_t text[kTextMaxChars];
    if (layout.size > 0 &&
        !obs.read(obs.read_ctx, layout.data, reinterpret_cast<unsigned char*>(text),
                  static_cast<size_t>(layout.size) * 2)) {
        obs.counters->unreadable.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedUnreadable;
        return out;
    }

    if (mode == kTextModeDryRun) {
        const uint32_t n = obs.ring->claimed.fetch_add(1, std::memory_order_relaxed);
        if (n >= static_cast<uint32_t>(kTextSampleCap) || n >= obs.sample_limit) {
            obs.counters->skipped.fetch_add(1, std::memory_order_relaxed);
            out.action = TextAction::Throttled;
            return out;
        }
        TextSampleRecord& rec = obs.ring->slots[n];
        rec.seq = static_cast<uint64_t>(n) + 1;
        rec.self = builder;
        rec.caller = caller_addr;
        rec.vptr = 0;
        rec.impl = 0;
        rec.impl_vptr = 0;
        if (builder != 0) {
            // C1: which object does the 16 B thunk actually forward to? Record
            // the builder's vptr, the pointer at [builder+8] and *its* vptr.
            unsigned char hdr[16];
            if (obs.read(obs.read_ctx, builder, hdr, sizeof(hdr))) {
                rec.vptr = static_cast<uintptr_t>(load_u64(hdr));
                rec.impl = static_cast<uintptr_t>(load_u64(hdr + 8));
                if (rec.impl != 0) {
                    unsigned char vp[8];
                    if (obs.read(obs.read_ctx, rec.impl, vp, sizeof(vp))) {
                        rec.impl_vptr = static_cast<uintptr_t>(load_u64(vp));
                    }
                }
            }
        }
        rec.data = layout.data;
        rec.len = static_cast<uint32_t>(layout.size);
        rec.long_form = layout.long_form ? 1 : 0;
        size_t units = static_cast<size_t>(layout.size);
        if (units > kTextSamplePrefixUnits) units = kTextSamplePrefixUnits;
        rec.prefix_bytes = static_cast<uint32_t>(units * 2);
        if (units > 0) std::memcpy(rec.prefix, text, units * 2);
        obs.ring->ready[n].store(1, std::memory_order_release);
        obs.counters->sampled.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::Sampled;
        return out;
    }

    // Apply mode: at most one edit per text (first matching rule, first hit).
    obs.counters->examined.fetch_add(1, std::memory_order_relaxed);
    const TextPlan plan = text_plan_rewrite(text, static_cast<size_t>(layout.size), layout.cap,
                                            obs.rules, obs.rule_count, caller);
    out.rule = plan.rule;
    if (!plan.applies) {
        out.action = TextAction::SkippedNoRule;
        return out;
    }
    obs.counters->matches.fetch_add(1, std::memory_order_relaxed);
    if (!plan.fits) {
        obs.counters->skipped.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedNoFit;
        return out;
    }
    if (!obs.write) {
        obs.counters->skipped.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedWriteFailed;
        return out;
    }
    char16_t built[kTextMaxChars + 1];
    if (plan.match_off > 0) std::memcpy(built, text, plan.match_off * 2);
    size_t pos = plan.match_off;
    if (plan.replace_len > 0) {
        const TextRule& rule = obs.rules[plan.rule];
        std::memcpy(built + pos, rule.replace.data(), plan.replace_len * 2);
        pos += plan.replace_len;
    }
    const size_t tail = plan.match_off + plan.match_len;
    const size_t tail_len = static_cast<size_t>(layout.size) - tail;
    if (tail_len > 0) {
        std::memcpy(built + pos, text + tail, tail_len * 2);
        pos += tail_len;
    }
    built[pos] = 0;
    if (pos != plan.new_len) {
        obs.counters->skipped.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedWriteFailed;
        return out;
    }
    if (!obs.write(obs.write_ctx, layout.data, reinterpret_cast<const unsigned char*>(built),
                   plan.new_len * 2 + 2)) {
        obs.counters->skipped.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedWriteFailed;
        return out;
    }
    unsigned char size_bytes[8] = {};
    u16string_encode_size(layout.long_form, plan.new_len, size_bytes);
    if (!obs.write(obs.write_ctx, self + u16string_size_offset(layout.long_form), size_bytes,
                   u16string_size_width(layout.long_form))) {
        obs.counters->skipped.fetch_add(1, std::memory_order_relaxed);
        out.action = TextAction::SkippedWriteFailed;
        return out;
    }
    obs.counters->rewritten.fetch_add(1, std::memory_order_relaxed);
    out.new_len = plan.new_len;
    out.action = TextAction::Rewritten;
    return out;
}

// ---------------------------------------------------------------------------
// Status JSON

namespace {

void json_escape(std::string& out, const char* text) {
    for (const char* p = text; p && *p; ++p) {
        const unsigned char c = static_cast<unsigned char>(*p);
        if (c == '"' || c == '\\') {
            out += '\\';
            out += static_cast<char>(c);
        } else if (c < 0x20 || c >= 0x7f) {
            char escaped[8];
            std::snprintf(escaped, sizeof(escaped), "\\u%04x", c);
            out += escaped;
        } else {
            out += static_cast<char>(c);
        }
    }
}

std::string hex_ptr(uintptr_t value) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "0x%llx", static_cast<unsigned long long>(value));
    return buf;
}

}  // namespace

std::string text_status_json(const TextRewriteStatus& status) {
    std::string out = "{\"enabled\":";
    out += status.enabled ? "true" : "false";
    out += ",\"dry_run\":";
    out += status.dry_run ? "true" : "false";
    out += ",\"gate\":\"";
    json_escape(out, status.gate);
    out += "\",\"installed\":";
    out += status.installed ? "true" : "false";
    out += ",\"hook\":{\"addr\":\"";
    out += hex_ptr(status.addr);
    out += "\",\"base\":\"";
    out += hex_ptr(status.base);
    out += "\",\"guard_ok\":";
    out += status.guard_ok ? "true" : "false";
    out += ",\"thunk_ok\":";
    out += status.thunk_ok ? "true" : "false";
    out += ",\"source\":\"";
    json_escape(out, status.source);
    out += "\"}";
    char numbers[384];
    std::snprintf(numbers, sizeof(numbers),
                  ",\"rules\":%d,\"dropped_non_neutral\":%d,\"dropped_overflow\":%d,"
                  "\"sample_limit\":%u,\"retry_attempts\":%u,\"counters\":{\"calls\":%llu,"
                  "\"sampled\":%llu,"
                  "\"examined\":%llu,\"matches\":%llu,\"rewritten\":%llu,\"skipped\":%llu,"
                  "\"unreadable\":%llu}",
                  status.rules, status.dropped_non_neutral, status.dropped_overflow,
                  status.sample_limit, status.retry_attempts,
                  static_cast<unsigned long long>(status.calls),
                  static_cast<unsigned long long>(status.sampled),
                  static_cast<unsigned long long>(status.examined),
                  static_cast<unsigned long long>(status.matches),
                  static_cast<unsigned long long>(status.rewritten),
                  static_cast<unsigned long long>(status.skipped),
                  static_cast<unsigned long long>(status.unreadable));
    out += numbers;
    out += ",\"reason\":\"";
    json_escape(out, status.reason);
    out += "\"}";
    return out;
}

bool text_export_guard(uint64_t vaddr, const char* name, const char* words, ExportGuard* out) {
    if (!out) return false;
    ExportGuard guard;
    guard.vaddr = vaddr;
    guard.name = name;
    size_t len = 0;
    if (!maps_parse_guard_words(words, guard.bytes, sizeof(guard.bytes), &len) || len < 4) {
        return false;
    }
    guard.len = len;
    *out = guard;
    return true;
}

RetryOutcome text_classify_failure(const char* reason) {
    if (!reason) return RetryOutcome::Stop;
    // The Flutter library is mapped after native_init: not finding it is the one
    // failure worth retrying.
    if (std::strcmp(reason, "lib_not_loaded") == 0) return RetryOutcome::Retry;
    if (std::strcmp(reason, "maps_unavailable") == 0) return RetryOutcome::Retry;
    return RetryOutcome::Stop;
}

bool text_gate_open(const GuardState& guard, const char** reason) {
    if (reason) *reason = nullptr;
    if (!guard.text_enabled) {
        if (reason) *reason = "off";
        return false;
    }
    // patch.enabled is the master switch of the whole patch section: with it off
    // the text module stays off even when patch.text is set, so a dry-run probe
    // cannot slip past the documented master switch.
    if (!guard.patch_enabled) {
        if (reason) *reason = "patch_off";
        return false;
    }
    if (guard.safe_lock || guard.crash_flag) {
        if (reason) *reason = "sentinel";
        return false;
    }
    if (!guard.config_valid) {
        if (reason) *reason = "config_invalid";
        return false;
    }
    return true;
}

// ===========================================================================
// Device glue (the host build keeps the stubs below so tests can assert that
// the module refuses to install outside the gallery process).
// ===========================================================================
#if !defined(_WIN32)

}  // namespace mgs

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <memory>
#include <mutex>
#include <thread>

#include "elf_symbols.h"
#include "frb_hook.h"
#include "maps_base.h"
#include "status_server.h"

namespace mgs {

extern "C" {

__attribute__((visibility("hidden"))) void* mgs_p25_backup = nullptr;

// Observe-only proxy for ParagraphBuilderImpl::addText(const u16string&).
// Same frame and register discipline as the device-verified P1a proxies:
// x0-x8 at 0x00..0x40, x29/x30 at 0x48, x18 at 0x58, q0-q7 at 0x60..0xdf,
// 224-byte frame, SP 16-byte aligned throughout. x3 carries x30 (the gallery
// call site, recorded as caller); the observer returns void and the original is
// re-entered through the backup, so addText's behaviour is unchanged.
extern "C" __attribute__((naked, noinline, used, visibility("hidden"))) void
mgs_p25_proxy(void) {
    __asm__ __volatile__(
            "sub sp, sp, #224\n"
            "stp x29, x30, [sp, #72]\n"
            "str x18, [sp, #88]\n"
            "stp x0, x1, [sp, #0]\n"
            "stp x2, x3, [sp, #16]\n"
            "stp x4, x5, [sp, #32]\n"
            "stp x6, x7, [sp, #48]\n"
            "str x8, [sp, #64]\n"
            "stp q0, q1, [sp, #96]\n"
            "stp q2, q3, [sp, #128]\n"
            "stp q4, q5, [sp, #160]\n"
            "stp q6, q7, [sp, #192]\n"
            "mov x3, x30\n"
            "mov x2, x1\n"
            "mov x1, x0\n"
            "mov x0, #0\n"
            "bl mgs_p25_observe\n"
            "ldp x0, x1, [sp, #0]\n"
            "ldp x2, x3, [sp, #16]\n"
            "ldp x4, x5, [sp, #32]\n"
            "ldp x6, x7, [sp, #48]\n"
            "ldr x8, [sp, #64]\n"
            "ldp q0, q1, [sp, #96]\n"
            "ldp q2, q3, [sp, #128]\n"
            "ldp q4, q5, [sp, #160]\n"
            "ldp q6, q7, [sp, #192]\n"
            "ldr x18, [sp, #88]\n"
            "ldp x29, x30, [sp, #72]\n"
            "add sp, sp, #224\n"
            "adrp x16, mgs_p25_backup\n"
            "add x16, x16, :lo12:mgs_p25_backup\n"
            "ldr x16, [x16]\n"
            "cbz x16, 99f\n"
            "br x16\n"
            "99:\n"
            "ret\n");
}

}  // extern "C"

namespace {

constexpr off_t kMaxSampleLogBytes = 1024 * 1024;
constexpr size_t kSampleLinesPerTick = 8;

struct P25Runtime {
    std::atomic<bool> starting{false};
    std::atomic<uint32_t> retry_attempts{0};
    std::atomic<bool> stop{false};
    std::thread thread;
    std::string data_dir;
    TextSampleRing ring;
    TextCounters counters;
    std::atomic<int64_t> last_sample_ms{0};
    std::atomic<int> mode{kTextModeOff};
    std::vector<TextRule> rules;
    std::atomic<bool> installed{false};
    void* backup = nullptr;
    StatusStore* status_store = nullptr;
    std::mutex status_mu;
    TextRewriteStatus status;
    std::atomic<bool> log_full{false};
};

P25Runtime g_p25;
TextObserver g_observer;

bool text_write_direct(void* /*ctx*/, uintptr_t addr, const unsigned char* in, size_t len) {
    if (!addr || (!in && len)) return false;
    std::memcpy(reinterpret_cast<void*>(addr), in, len);
    return true;
}

void p25_append_line(const std::string& path, const char* line, size_t len) {
    const int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return;
    struct stat st {};
    if (fstat(fd, &st) == 0 && st.st_size >= kMaxSampleLogBytes) {
        close(fd);
        g_p25.log_full.store(true, std::memory_order_relaxed);
        return;
    }
    size_t off = 0;
    while (off < len) {
        const ssize_t n = write(fd, line + off, len - off);
        if (n <= 0) break;
        off += static_cast<size_t>(n);
    }
    const char nl = '\n';
    (void)!write(fd, &nl, 1);
    close(fd);
}

TextRewriteStatus p25_snapshot() {
    TextRewriteStatus out;
    {
        std::lock_guard<std::mutex> lock(g_p25.status_mu);
        out = g_p25.status;
    }
    out.installed = g_p25.installed.load(std::memory_order_relaxed);
    out.calls = g_p25.counters.calls.load(std::memory_order_relaxed);
    out.sampled = g_p25.counters.sampled.load(std::memory_order_relaxed);
    out.examined = g_p25.counters.examined.load(std::memory_order_relaxed);
    out.matches = g_p25.counters.matches.load(std::memory_order_relaxed);
    out.rewritten = g_p25.counters.rewritten.load(std::memory_order_relaxed);
    out.skipped = g_p25.counters.skipped.load(std::memory_order_relaxed);
    out.unreadable = g_p25.counters.unreadable.load(std::memory_order_relaxed);
    return out;
}

void p25_publish(StatusStore* status) {
    if (!status) return;
    status->set_p25(text_status_json(p25_snapshot()));
}

void p25_status_reason(const char* reason) {
    std::lock_guard<std::mutex> lock(g_p25.status_mu);
    std::snprintf(g_p25.status.reason, sizeof(g_p25.status.reason), "%s", reason);
}

void p25_thread_main(std::string data_dir, uint32_t rate_ms) {
    const std::string log_path = data_dir + "/p25_sample.log";
    uint32_t next = 0;
    uint64_t last_publish = 0;
    StatusStore* const store = g_p25.status_store;
    while (!g_p25.stop.load(std::memory_order_relaxed)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(rate_ms));
        const uint32_t claimed = g_p25.ring.claimed.load(std::memory_order_acquire);
        const uint32_t limit =
                claimed < static_cast<uint32_t>(kTextSampleCap) ? claimed : kTextSampleCap;
        size_t written = 0;
        char line[640];
        for (uint32_t i = next; i < limit && written < kSampleLinesPerTick; ++i) {
            if (g_p25.ring.ready[i].load(std::memory_order_acquire) != 1) break;
            const size_t n = text_format_sample(g_p25.ring.slots[i], line, sizeof(line));
            if (n > 0 && !g_p25.log_full.load(std::memory_order_relaxed)) {
                p25_append_line(log_path, line, n);
            }
            g_p25.ring.ready[i].store(2, std::memory_order_release);
            next = i + 1;
            ++written;
        }
        const uint64_t now = text_now_ms();
        if (now - last_publish >= 1000) {
            last_publish = now;
            p25_publish(store);
        }
    }
}

// Finds the on-disk path of the library that owns the verified base.
std::string p25_library_path(const std::vector<MapsRegion>& regions) {
    for (const MapsRegion& region : regions) {
        if (region.offset == 0 && maps_path_matches(region.path, kP25FlutterLib)) {
            return region.path;
        }
    }
    for (const MapsRegion& region : regions) {
        if (maps_path_matches(region.path, kP25FlutterLib)) return region.path;
    }
    return {};
}

}  // namespace

// Proxy entry: x0 slot (always 0), x1 this, x2 text pointer, x3 caller. The
// observer re-reads the u16string object itself, so the pointer argument is
// only a sanity signal that the call passed a real reference.
extern "C" __attribute__((used, visibility("hidden"))) void mgs_p25_observe(
        int slot, unsigned long long self, unsigned long long text, unsigned long long caller) {
    static_cast<void>(slot);
    text_observe(text, self, caller, "addText", g_observer);
}

RetryOutcome text_start_for_process(const char* data_dir, const GuardState& guard,
                                    StatusStore* status, const std::atomic<bool>* cancel) {
    if (!data_dir || !*data_dir) return RetryOutcome::Stop;
    if (g_p25.installed.load(std::memory_order_relaxed)) return RetryOutcome::Done;
    if (g_p25.starting.exchange(true)) return RetryOutcome::Retry;
    g_p25.data_dir = data_dir;
    g_p25.status_store = status;
    {
        std::lock_guard<std::mutex> lock(g_p25.status_mu);
        g_p25.status = TextRewriteStatus{};
        g_p25.status.enabled = guard.text_enabled;
        g_p25.status.dry_run = guard.text_enabled ? guard.text_sample_only : false;
        g_p25.status.sample_limit = static_cast<uint32_t>(guard.text_sample_limit);
        std::snprintf(g_p25.status.gate, sizeof(g_p25.status.gate), "%s",
                      !guard.text_enabled ? "off" : (guard.text_sample_only ? "dry_run" : "apply"));
    }
    TextCompileStats compile_stats;
    text_compile_rules(guard.text_rules, &g_p25.rules, &compile_stats);
    {
        std::lock_guard<std::mutex> lock(g_p25.status_mu);
        g_p25.status.rules = static_cast<int>(g_p25.rules.size());
        g_p25.status.dropped_non_neutral = compile_stats.dropped_non_neutral;
        g_p25.status.dropped_overflow = compile_stats.dropped_overflow;
    }
    // Gate order lives in text_gate_open (pure, host-tested). Default off stays
    // silent: nothing is resolved, nothing is hooked and nothing is logged.
    const char* gate_reason = nullptr;
    if (!text_gate_open(guard, &gate_reason)) {
        if (std::strcmp(gate_reason, "off") != 0) {
            p25_status_reason(gate_reason);
            engine_log(data_dir, "p25_skip reason=%s", gate_reason);
        }
        p25_publish(status);
        g_p25.starting.store(false);
        return RetryOutcome::Stop;
    }
    if (!guard.text_sample_only && g_p25.rules.empty()) {
        // Apply mode without a rule can only burn syscalls; refuse it.
        p25_status_reason("no_rules");
        engine_log(data_dir, "p25_skip reason=no_rules");
        p25_publish(status);
        g_p25.starting.store(false);
        return RetryOutcome::Stop;
    }
    std::vector<MapsRegion> regions;
    if (maps_read_self(&regions) == 0 || regions.empty()) {
        p25_status_reason("maps_unavailable");
        engine_log(data_dir, "p25_skip reason=maps_unavailable retry=1");
        p25_publish(status);
        g_p25.starting.store(false);
        return RetryOutcome::Retry;
    }
    ExportGuard thunk_guard;
    ExportGuard addtext_guard;
    // The thunk guard is a full 4-instruction sequence; the addText prologue is
    // only the first two instructions, so both are built through text_export_guard
    // (maps_export_guard demands a 16-byte guard and would reject the prologue).
    if (!text_export_guard(kP25AddTextThunkVaddr, "AddText_thunk", kP25AddTextThunkWords,
                           &thunk_guard) ||
        !text_export_guard(kP25AddTextVaddr, "ParagraphBuilderImpl_addText", kP25AddTextWords,
                           &addtext_guard)) {
        p25_status_reason("guard_parse");
        engine_log(data_dir, "p25_skip reason=guard_parse");
        p25_publish(status);
        g_p25.starting.store(false);
        return RetryOutcome::Stop;
    }
    MapsBaseSearchStats search_stats;
    const uintptr_t base = maps_find_verified_base(regions, kP25FlutterLib, maps_read_self_mem,
                                                   nullptr, &thunk_guard, 1, &search_stats);
    if (base == 0) {
        // Distinguish "the library is not mapped yet" (transient: retry) from
        // "mapped, but the measured thunk bytes changed" (terminal: fail closed).
        bool lib_present = false;
        for (const MapsRegion& region : regions) {
            if (maps_path_matches(region.path, kP25FlutterLib)) {
                lib_present = true;
                break;
            }
        }
        const char* reason = lib_present ? "thunk_mismatch" : "lib_not_loaded";
        p25_status_reason(reason);
        engine_log(data_dir, "p25_skip reason=%s candidates=%d elf=%d", reason,
                   search_stats.candidates, search_stats.elf_headers);
        p25_publish(status);
        g_p25.starting.store(false);
        return text_classify_failure(reason);
    }
    {
        std::lock_guard<std::mutex> lock(g_p25.status_mu);
        g_p25.status.base = base;
        g_p25.status.base_ok = true;
        g_p25.status.thunk_ok = true;
    }
    if (!maps_check_export(maps_read_self_mem, nullptr, base, addtext_guard)) {
        p25_status_reason("addtext_prologue_mismatch");
        engine_log(data_dir, "p25_skip reason=addtext_prologue_mismatch base=0x%llx",
                   static_cast<unsigned long long>(base));
        p25_publish(status);
        g_p25.starting.store(false);
        return RetryOutcome::Stop;
    }
    const uintptr_t addtext = base + kP25AddTextVaddr;
    {
        std::lock_guard<std::mutex> lock(g_p25.status_mu);
        g_p25.status.guard_ok = true;
        g_p25.status.addr = addtext;
        std::snprintf(g_p25.status.source, sizeof(g_p25.status.source), "%s", "vaddr");
    }
    // Cross-check the measured offset against .gnu_debugdata. A symbol that
    // resolves to a different address means the build moved: fail closed.
    const std::string so_path = p25_library_path(regions);
    if (!so_path.empty()) {
        uintptr_t addresses[kP25AddTextSymbolCount] = {};
        uint64_t sizes[kP25AddTextSymbolCount] = {};
        char err[128] = {};
        if (resolve_mini_debug_symbols(so_path.c_str(), base, kP25AddTextSymbols,
                                       kP25AddTextSymbolCount, addresses, sizes, err,
                                       sizeof(err))) {
            for (size_t i = 0; i < kP25AddTextSymbolCount; ++i) {
                if (addresses[i] == 0) continue;
                if (addresses[i] != addtext) {
                    p25_status_reason("symbol_offset_changed");
                    engine_log(data_dir,
                               "p25_skip reason=symbol_offset_changed sym=0x%llx addr=0x%llx",
                               static_cast<unsigned long long>(addresses[i]),
                               static_cast<unsigned long long>(addtext));
                    p25_publish(status);
                    g_p25.starting.store(false);
                    return RetryOutcome::Stop;
                }
                std::lock_guard<std::mutex> lock(g_p25.status_mu);
                std::snprintf(g_p25.status.source, sizeof(g_p25.status.source), "%s", "debugdata");
                break;
            }
        }
    }
    const FrbHookApi api = frb_hook_api();
    if (!api.hook) {
        p25_status_reason("no_hook_api");
        engine_log(data_dir, "p25_skip reason=no_hook_api");
        p25_publish(status);
        g_p25.starting.store(false);
        return RetryOutcome::Stop;
    }
    text_ring_reset(&g_p25.ring);
    g_observer = TextObserver{};
    g_observer.rules = g_p25.rules.data();
    g_observer.rule_count = g_p25.rules.size();
    g_observer.sample_limit = static_cast<uint32_t>(guard.text_sample_limit);
    g_observer.rate_ms = static_cast<uint32_t>(guard.text_rate_ms);
    g_observer.read = maps_read_self_mem;
    g_observer.read_ctx = nullptr;
    g_observer.write = text_write_direct;
    g_observer.write_ctx = nullptr;
    g_observer.ring = &g_p25.ring;
    g_observer.counters = &g_p25.counters;
    g_observer.caller = "addText";
    g_observer.last_sample_ms = &g_p25.last_sample_ms;
    g_observer.mode = &g_p25.mode;
    g_p25.mode.store(guard.text_sample_only ? kTextModeDryRun : kTextModeApply,
                     std::memory_order_relaxed);
    mgs_p25_backup = nullptr;
    const int rc = api.hook(reinterpret_cast<void*>(addtext),
                            reinterpret_cast<void*>(&mgs_p25_proxy), &mgs_p25_backup);
    if (rc != 0 || !mgs_p25_backup) {
        mgs_p25_backup = nullptr;
        g_p25.mode.store(kTextModeOff, std::memory_order_relaxed);
        p25_status_reason(rc != 0 ? "install_failed" : "no_backup");
        engine_log(data_dir, "p25_skip reason=%s addr=0x%llx rc=%d",
                   rc != 0 ? "install_failed" : "no_backup",
                   static_cast<unsigned long long>(addtext), rc);
        p25_publish(status);
        g_p25.starting.store(false);
        return RetryOutcome::Stop;
    }
    g_p25.backup = mgs_p25_backup;
    g_p25.installed.store(true, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(g_p25.status_mu);
        g_p25.status.installed = true;
    }
    g_p25.stop.store(false, std::memory_order_relaxed);
    const uint32_t rate_ms = static_cast<uint32_t>(guard.text_rate_ms);
    g_p25.thread = std::thread(p25_thread_main, std::string(data_dir), rate_ms);
    engine_log(data_dir,
               "p25_install gate=%s addr=0x%llx base=0x%llx rules=%d sample_limit=%u rate_ms=%u",
               guard.text_sample_only ? "dry_run" : "apply",
               static_cast<unsigned long long>(addtext), static_cast<unsigned long long>(base),
               static_cast<int>(g_p25.rules.size()), guard.text_sample_limit, rate_ms);
    p25_publish(status);
    g_p25.starting.store(false);
    (void)cancel;
    return RetryOutcome::Done;
}

// ---------------------------------------------------------------------------
// Bounded background retry (F1 pattern, shared with P2.6 via retry_policy.h).
// libhyper_os_flutter.so is mapped after native_init, so the synchronous attempt
// above normally reports lib_not_loaded; the loop below keeps trying once every
// 250 ms for up to 60 s and stops at the first install or terminal failure.

namespace {
std::atomic<bool> g_p25_retry_running{false};
std::atomic<bool> g_p25_retry_stop{false};

struct P25RetryCtx {
    std::string data_dir;
    GuardState guard;
    StatusStore* status = nullptr;
    const std::atomic<bool>* cancel = nullptr;
};

RetryOutcome p25_retry_attempt(void* p) {
    auto* ctx = static_cast<P25RetryCtx*>(p);
    const uint32_t attempt = g_p25.retry_attempts.fetch_add(1, std::memory_order_relaxed) + 1;
    {
        std::lock_guard<std::mutex> lock(g_p25.status_mu);
        g_p25.status.retry_attempts = attempt;
    }
    // Publish before the attempt so /status shows the retry is live.
    p25_publish(ctx->status);
    return text_start_for_process(ctx->data_dir.c_str(), ctx->guard, ctx->status, ctx->cancel);
}

RetryStop p25_retry_should_stop(void* p) {
    auto* ctx = static_cast<P25RetryCtx*>(p);
    if (g_p25_retry_stop.load(std::memory_order_relaxed)) return RetryStop::Shutdown;
    if (ctx->cancel && ctx->cancel->load()) return RetryStop::Cancelled;
    const std::string lock = ctx->data_dir + "/SAFE_LOCK";
    if (access(lock.c_str(), F_OK) == 0) return RetryStop::SafeLock;
    return RetryStop::None;
}

void p25_retry_sleep(void* /*ctx*/, uint32_t ms) {
    std::this_thread::sleep_for(std::chrono::milliseconds(ms));
}

}  // namespace

bool text_start_retry_for_process(const char* data_dir, const GuardState& guard,
                                  StatusStore* status, const std::atomic<bool>* cancel,
                                  const RetryPlan& plan) {
    if (!data_dir || !*data_dir) return false;
    // Default off and the patch gate both keep the thread from ever existing.
    if (!guard.patch_enabled || !guard.text_enabled) return false;
    if (guard.safe_lock || guard.crash_flag) return false;
    // Without libxposed's hook_func a retry can never succeed; the synchronous
    // attempt already logged p25_skip reason=no_hook_api.
    if (!frb_hook_api().hook) return false;
    bool expected = false;
    if (!g_p25_retry_running.compare_exchange_strong(expected, true)) return false;
    g_p25_retry_stop.store(false, std::memory_order_relaxed);
    g_p25.retry_attempts.store(0, std::memory_order_relaxed);
    auto ctx = std::make_shared<P25RetryCtx>();
    ctx->data_dir = data_dir;
    ctx->guard = guard;
    ctx->status = status;
    ctx->cancel = cancel;
    std::thread([ctx, plan] {
        RetryHooks hooks;
        hooks.attempt = p25_retry_attempt;
        hooks.should_stop = p25_retry_should_stop;
        hooks.sleep_ms = p25_retry_sleep;
        hooks.ctx = ctx.get();
        uint32_t attempts = 0;
        const RetryEnd end = retry_run(plan, hooks, &attempts);
        switch (end) {
            case RetryEnd::Done:
                break;  // the successful attempt already logged p25_install
            case RetryEnd::Exhausted:
                engine_log(ctx->data_dir.c_str(),
                           "p25_retry_off reason=lib_not_loaded attempts=%u", attempts);
                break;
            case RetryEnd::Stopped:
                engine_log(ctx->data_dir.c_str(), "p25_retry_off reason=stopped attempts=%u",
                           attempts);
                break;
            case RetryEnd::Aborted:
                break;  // the failing attempt already logged its p25_skip reason
        }
        p25_publish(ctx->status);
        g_p25_retry_running.store(false, std::memory_order_relaxed);
    }).detach();
    return true;
}

void text_stop_for_process() {
    const FrbHookApi api = frb_hook_api();
    g_p25_retry_stop.store(true, std::memory_order_relaxed);
    g_p25.mode.store(kTextModeOff, std::memory_order_relaxed);
    if (api.unhook && mgs_p25_backup) api.unhook(mgs_p25_backup);
    mgs_p25_backup = nullptr;
    g_p25.backup = nullptr;
    g_p25.installed.store(false, std::memory_order_relaxed);
    g_p25.stop.store(true, std::memory_order_relaxed);
    if (g_p25.thread.joinable()) g_p25.thread.join();
    g_p25.stop.store(false, std::memory_order_relaxed);
    std::lock_guard<std::mutex> lock(g_p25.status_mu);
    g_p25.status.installed = false;
}

bool text_hook_installed() { return g_p25.installed.load(std::memory_order_relaxed); }

TextRewriteStatus text_current_status() { return p25_snapshot(); }

#else  // _WIN32

RetryOutcome text_start_for_process(const char* /*data_dir*/, const GuardState& /*guard*/,
                                    StatusStore* /*status*/,
                                    const std::atomic<bool>* /*cancel*/) {
    return RetryOutcome::Stop;
}

bool text_start_retry_for_process(const char* /*data_dir*/, const GuardState& /*guard*/,
                                  StatusStore* /*status*/, const std::atomic<bool>* /*cancel*/,
                                  const RetryPlan& /*plan*/) {
    return false;
}

void text_stop_for_process() {}

bool text_hook_installed() { return false; }

TextRewriteStatus text_current_status() {
    TextRewriteStatus status;
    status.enabled = false;
    status.dry_run = false;
    std::snprintf(status.reason, sizeof(status.reason), "%s", "host_build");
    return status;
}

#endif  // !_WIN32

}  // namespace mgs

