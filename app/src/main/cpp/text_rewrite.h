// P2.5 display-layer text rewrite (dry-run first).
//
// Goal: rewrite status labels at the engine's single text entry point without
// touching the gallery's state machine and without reversing Dart.
//
// Target choice (plan P2.5 + appendix C1). The vtable slot ParagraphBuilderSkia
// ::AddText(u16)@0xb3ec48 is a 16-byte tail-call thunk:
//     ldr x0,[x0,#8]; ldr x8,[x0]; ldr x2,[x8,#0x28]; br x2
// so it has no room for a trampoline and its own "this" is *not* the builder.
// The real implementation, skia::textlayout::ParagraphBuilderImpl::addText(
// const std::u16string&)@0xb780a8 (96 B, prologue f81e0ffe a9014ff4), is the
// hook point. Its address is resolved through libhyper_os_flutter.so's
// .gnu_debugdata symbol table when the exact mangled name is present, and is
// otherwise taken from the measured offset; *both* the thunk bytes and the
// addText prologue must match the measured build before anything is installed,
// so a gallery update disables the module instead of corrupting it.
//
// Safety model, in order of precedence:
//   * default off: patch.text=false resolves nothing, hooks nothing, logs
//     nothing. patch.text_dry_run defaults to true even when the module is on.
//   * SAFE_LOCK / CRASH sentinels: the module is not started at all.
//   * dry-run only samples: the first N texts (patch.text_sample_limit) are
//     copied into a preallocated lock-free ring by the UI-thread hook (no
//     allocation, no locks, no logging) and a separate flush thread appends
//     them to <data_dir>/p25_sample.log at most once per patch.text_rate_ms.
//   * replace mode rewrites the *argument* std::u16string in place. A rule only
//     applies when the caller tag matches ("text + caller" double condition),
//     the replacement fits the string's existing capacity (never grows, so the
//     engine's allocator is never entered), and the replacement is neutral
//     (text_replacement_is_neutral). A rule that would claim "已备份"/"已同步"
//     is rejected at load time: this module may reword a label, never invent a
//     backup state (plan §8-8).
//   * unmatched texts are passed through byte-for-byte (zero copies); with the
//     module off or uninstalled the gallery's own text path is untouched.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "guard.h"
#include "maps_base.h"
#include "retry_policy.h"

namespace mgs {

class StatusStore;

// ---------------------------------------------------------------------------
// Measured anchors (gallery 5.4.2.26-1008-cn; P0.0/P2.5 survey, appendix C1).
constexpr const char* kP25FlutterLib = "libhyper_os_flutter.so";
// The 16 B thunk we deliberately do not hook; kept for the version guard.
constexpr uint64_t kP25AddTextThunkVaddr = 0xb3ec48;
constexpr const char* kP25AddTextThunkWords = "f9400400 f9400008 f9401502 d61f0040";
// skia::textlayout::ParagraphBuilderImpl::addText(const std::u16string&).
constexpr uint64_t kP25AddTextVaddr = 0xb780a8;
constexpr const char* kP25AddTextWords = "f81e0ffe a9014ff4";
// Exact mangled names tried in .gnu_debugdata (Itanium mangling of u16string).
constexpr const char* kP25AddTextSymbols[2] = {
        "_ZN4skia10textlayout20ParagraphBuilderImpl7addTextERKNSt3__112basic_stringIDiNS2_9char_traitsIDiEENS2_9allocatorIDiEEEE",
        "_ZN4skia10textlayout20ParagraphBuilderImpl7addTextERKNSt3__112basic_stringIDsNS2_9char_traitsIDsEENS2_9allocatorIDsEEEE",
};
constexpr size_t kP25AddTextSymbolCount = 2;

// ---------------------------------------------------------------------------
// libc++ std::u16string layout (NDK 30 sysroot, default non-ALTERNATE string):
//   long : {cap:63|is_long:1} at 0, size at 8, data pointer at 16
//   short: {size:7|is_long:1} at 0, 11 char16_t inline at 2  (sizeof == 24)
constexpr size_t kTextObjBytes = 24;
constexpr size_t kTextShortUnits = 11;   // __min_cap
constexpr size_t kTextShortMax = 10;     // __min_cap - 1
// Longer texts are counted and skipped, never partially rewritten.
constexpr size_t kTextMaxChars = 512;
constexpr size_t kTextSamplePrefixUnits = 64;
constexpr size_t kTextSamplePrefixBytes = kTextSamplePrefixUnits * 2;
constexpr int kTextSampleCap = 32;
constexpr int kTextSampleLimitMax = 32;
constexpr int kTextRateMsMin = 50;
constexpr int kTextRateMsMax = 5000;
constexpr size_t kTextMaxMatchChars = 96;
constexpr size_t kTextMaxReplaceChars = 96;

// ---------------------------------------------------------------------------
// std::u16string decoding (pure).

struct U16Layout {
    bool long_form = false;
    uint64_t size = 0;
    uint64_t cap = 0;
    uintptr_t data = 0;  // absolute address of the first char16_t
};

// Decodes the 24-byte rep. Returns false when the header is inconsistent
// (long form with size > cap, absurd capacity, null/odd data pointer, or a
// short form claiming more than 10 units).
bool u16string_layout(const unsigned char* obj, size_t obj_len, uintptr_t obj_addr,
                      U16Layout* out);
// Offset and width of the size field inside the rep, and its encoding.
size_t u16string_size_offset(bool long_form);
size_t u16string_size_width(bool long_form);
void u16string_encode_size(bool long_form, uint64_t size, unsigned char* out);

// ---------------------------------------------------------------------------
// Rules and the neutral-wording red line.

struct TextRule {
    std::vector<char16_t> match;
    std::vector<char16_t> replace;
    std::string caller;  // "" = any caller
};

struct TextCompileStats {
    int accepted = 0;
    int dropped_empty = 0;
    int dropped_too_long = 0;
    int dropped_bad_utf8 = 0;
    int dropped_non_neutral = 0;
    int dropped_overflow = 0;
};

// Strict UTF-8 -> UTF-16 (rejects overlongs, lone surrogates, truncation).
bool text_utf8_to_utf16(const std::string& in, std::vector<char16_t>* out, size_t max_chars);
bool text_utf16_to_utf8(const char16_t* in, size_t len, std::string* out);

// A replacement that claims a backup/upload/sync result is forbidden: the
// engine can only reword a label, never fabricate state (plan §8-8).
bool text_replacement_is_neutral(const std::string& replacement_utf8);
// First forbidden token found (UTF-8), or nullptr when the text is neutral.
const char* text_non_neutral_token(const std::string& replacement_utf8);
size_t text_neutral_token_count();
const char* text_neutral_token(size_t index);

// Compiles config rules; drops invalid, oversized and non-neutral entries.
size_t text_compile_rules(const std::vector<TextRuleConfig>& in, std::vector<TextRule>* out,
                          TextCompileStats* stats);

// ---------------------------------------------------------------------------
// Rewrite planning (pure, one edit per text: first matching rule, first hit).

struct TextPlan {
    bool applies = false;
    bool fits = false;   // new_len <= cap: in-place, no allocator entry
    size_t old_len = 0;
    size_t new_len = 0;
    size_t match_off = 0;
    size_t match_len = 0;
    size_t replace_len = 0;
    int rule = -1;
};

TextPlan text_plan_rewrite(const char16_t* text, size_t len, uint64_t cap,
                           const TextRule* rules, size_t rule_count, const char* caller);

// ---------------------------------------------------------------------------
// Dry-run sampling: a preallocated ring the hook fills without allocating or
// locking. ready[n] flips to 1 with release ordering once slot n is complete;
// the flush thread only reads slots whose ready is 1.

struct TextSampleRecord {
    uint64_t seq = 0;
    uintptr_t self = 0;       // ParagraphBuilderImpl*
    uintptr_t vptr = 0;       // *(void**)self
    uintptr_t impl = 0;       // [self+8] (C1: which object the thunk forwards to)
    uintptr_t impl_vptr = 0;  // *(void**)[self+8]
    uintptr_t caller = 0;     // x30 of the gallery call site
    uintptr_t data = 0;
    uint32_t len = 0;
    uint32_t prefix_bytes = 0;
    uint8_t long_form = 0;
    uint8_t pad[3] = {};
    uint8_t prefix[kTextSamplePrefixBytes] = {};
};

struct TextSampleRing {
    TextSampleRecord slots[kTextSampleCap];
    std::atomic<uint8_t> ready[kTextSampleCap] = {};
    std::atomic<uint32_t> claimed{0};
    std::atomic<uint32_t> flushed{0};  // written by the flush thread only
};

void text_ring_reset(TextSampleRing* ring);
// Formats one log line; returns bytes written (without NUL) or 0 when short.
size_t text_format_sample(const TextSampleRecord& rec, char* out, size_t cap);

struct TextCounters {
    std::atomic<uint64_t> calls{0};
    std::atomic<uint64_t> sampled{0};
    std::atomic<uint64_t> examined{0};
    std::atomic<uint64_t> matches{0};
    std::atomic<uint64_t> rewritten{0};
    std::atomic<uint64_t> skipped{0};
    std::atomic<uint64_t> unreadable{0};
};

// ---------------------------------------------------------------------------
// The one observation entry point. Everything is injected (reader, writer,
// ring, counters, clock) so the host tests drive it with a fake memory image.

using TextMemRead = bool (*)(void* ctx, uintptr_t addr, unsigned char* out, size_t len);
using TextMemWrite = bool (*)(void* ctx, uintptr_t addr, const unsigned char* in, size_t len);

constexpr int kTextModeOff = 0;
constexpr int kTextModeDryRun = 1;
constexpr int kTextModeApply = 2;

struct TextObserver {
    const TextRule* rules = nullptr;
    size_t rule_count = 0;
    uint32_t sample_limit = 16;
    uint32_t rate_ms = 250;
    TextMemRead read = nullptr;
    void* read_ctx = nullptr;
    TextMemWrite write = nullptr;
    void* write_ctx = nullptr;
    TextSampleRing* ring = nullptr;
    TextCounters* counters = nullptr;
    const char* caller = "addText";
    std::atomic<int64_t>* last_sample_ms = nullptr;
    std::atomic<int>* mode = nullptr;
};

enum class TextAction {
    Off,
    Throttled,
    Sampled,
    Rewritten,
    SkippedUnreadable,
    SkippedTooLong,
    SkippedNoRule,
    SkippedNoFit,
    SkippedWriteFailed,
};

struct TextOutcome {
    TextAction action = TextAction::Off;
    size_t len = 0;
    size_t new_len = 0;
    int rule = -1;
    uintptr_t data = 0;
};

uint64_t text_now_ms();
// text_obj is the std::u16string argument (the rep that is read, sampled and
// rewritten); builder is ParagraphBuilderImpl* (its vptr and [builder+8] are
// recorded so the C1 question "which object does the thunk forward to" can be
// answered from the log). caller_addr is the x30 of the gallery call site,
// recorded for the caller double condition and the dry-run trace; caller is the
// symbolic tag.
TextOutcome text_observe(uintptr_t text_obj, uintptr_t builder, uintptr_t caller_addr,
                         const char* caller, TextObserver& obs);

// ---------------------------------------------------------------------------
// Read-only status for /status ("p25" object).

struct TextRewriteStatus {
    bool enabled = false;
    bool dry_run = false;
    bool installed = false;
    bool base_ok = false;
    bool thunk_ok = false;
    bool guard_ok = false;
    int rules = 0;
    int dropped_non_neutral = 0;
    int dropped_overflow = 0;
    uint32_t sample_limit = 0;
    uint64_t calls = 0;
    uint64_t sampled = 0;
    uint64_t examined = 0;
    uint64_t matches = 0;
    uint64_t rewritten = 0;
    uint64_t skipped = 0;
    uint64_t unreadable = 0;
    uint32_t retry_attempts = 0;
    uintptr_t base = 0;
    uintptr_t addr = 0;
    char gate[12] = "off";
    char source[16] = {};
    char reason[48] = {};
};

std::string text_status_json(const TextRewriteStatus& status);

// ---------------------------------------------------------------------------
// Retry classification and guard construction (pure: covered by the host tests).

// Maps a start failure reason to the retry decision. A missing library is
// transient and retried; every other reason (thunk/prologue/symbol mismatch,
// sentinel, missing hook API) is terminal, so a gallery update fails closed
// instead of being retried for a minute.
RetryOutcome text_classify_failure(const char* reason);

// Builds an ExportGuard from one to four instruction words. maps_export_guard()
// insists on a full 16-byte guard, but the addText prologue check only knows the
// first two instructions (f81e0ffe a9014ff4), so the guard is built here and
// still compares the exact bytes.
bool text_export_guard(uint64_t vaddr, const char* name, const char* words, ExportGuard* out);

// Gate order checked before any library work, shared by the device start path
// and the host tests so a config combination can be pinned down: master switch
// (patch.text), then the patch section's master switch (patch.enabled), then
// the SAFE_LOCK/CRASH sentinel, then config validity. Returns false and sets
// *reason (when reason is non-null) to one of "off", "patch_off", "sentinel",
// "config_invalid"; on true *reason is cleared.
bool text_gate_open(const GuardState& guard, const char** reason);

// ---------------------------------------------------------------------------
// Device entry points (host build keeps the stubs so the tests can assert the
// module refuses to install outside the gallery process).

RetryOutcome text_start_for_process(const char* data_dir, const GuardState& guard,
                                    StatusStore* status, const std::atomic<bool>* cancel);

// One immediate attempt plus the bounded background retry (250 ms x 240 by
// default). Starts only when the module is enabled, the patch gate is open and
// the hook API exists; returns false when no retry thread was started.
bool text_start_retry_for_process(const char* data_dir, const GuardState& guard,
                                  StatusStore* status, const std::atomic<bool>* cancel,
                                  const RetryPlan& plan);
void text_stop_for_process();
bool text_hook_installed();
TextRewriteStatus text_current_status();

}  // namespace mgs
