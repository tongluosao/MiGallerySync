// Bounded background retry shared by the P2.5 text rewrite and the P2.6 probe
// suite.
//
// Both features resolve symbols in a Flutter / gallery library that the hyper
// engine maps *after* native_init ran, so the first synchronous attempt almost
// always fails with "library not loaded". The FRB patch solved the same problem
// with a 250 ms x 240 loop (F1); this header holds the pure, injectable core of
// that loop so P2.5 / P2.6 share one implementation and the host tests can drive
// it without threads, sleeps or a device.
#pragma once

#include <cstdint>

namespace mgs {

// Outcome of a single install attempt.
enum class RetryOutcome {
    Done = 0,  // installed (or nothing left to do) -> stop retrying
    Retry,     // transient: the target library is not mapped yet -> keep trying
    Stop,      // terminal: build/layout mismatch, sentinel, no hook API -> fail closed
};

// Why the loop gave up before (or without) running an attempt.
enum class RetryStop {
    None = 0,
    SafeLock,   // <data_dir>/SAFE_LOCK appeared
    Cancelled,  // the caller's cancel flag was raised
    Shutdown,   // the engine tore the feature down
};

// How the loop ended.
enum class RetryEnd {
    Done = 0,   // an attempt reported Done
    Exhausted,  // every attempt reported Retry
    Stopped,    // should_stop asked us to give up
    Aborted,    // an attempt reported Stop (terminal failure)
};

struct RetryPlan {
    std::uint32_t interval_ms = 250;   // pause between attempts
    std::uint32_t max_attempts = 240;  // 240 * 250 ms = 60 s
};

struct RetryHooks {
    RetryOutcome (*attempt)(void* ctx) = nullptr;
    RetryStop (*should_stop)(void* ctx) = nullptr;            // optional
    void (*sleep_ms)(void* ctx, std::uint32_t ms) = nullptr;  // optional
    void* ctx = nullptr;
};

inline const char* retry_outcome_name(RetryOutcome outcome) {
    switch (outcome) {
        case RetryOutcome::Done: return "installed";
        case RetryOutcome::Retry: return "retry";
        case RetryOutcome::Stop: return "stop";
    }
    return "unknown";
}

inline const char* retry_end_name(RetryEnd end) {
    switch (end) {
        case RetryEnd::Done: return "installed";
        case RetryEnd::Exhausted: return "exhausted";
        case RetryEnd::Stopped: return "stopped";
        case RetryEnd::Aborted: return "aborted";
    }
    return "unknown";
}

inline const char* retry_stop_name(RetryStop stop) {
    switch (stop) {
        case RetryStop::None: return "none";
        case RetryStop::SafeLock: return "safe_lock";
        case RetryStop::Cancelled: return "cancelled";
        case RetryStop::Shutdown: return "shutdown";
    }
    return "unknown";
}

// Runs the bounded retry loop: one immediate attempt, then interval_ms between
// attempts, at most max_attempts attempts in total. should_stop is checked
// before every attempt (including the first) so SAFE_LOCK / cancel / shutdown
// win over another attempt. Pure: attempt, should_stop and sleep_ms are injected.
inline RetryEnd retry_run(const RetryPlan& plan, const RetryHooks& hooks,
                          std::uint32_t* attempts_out) {
    if (attempts_out) *attempts_out = 0;
    if (!hooks.attempt) return RetryEnd::Aborted;
    std::uint32_t max_attempts = plan.max_attempts;
    if (max_attempts < 1) max_attempts = 1;
    for (std::uint32_t attempt = 1; attempt <= max_attempts; ++attempt) {
        if (hooks.should_stop) {
            if (hooks.should_stop(hooks.ctx) != RetryStop::None) {
                if (attempts_out) *attempts_out = attempt - 1;
                return RetryEnd::Stopped;
            }
        }
        const RetryOutcome result = hooks.attempt(hooks.ctx);
        if (attempts_out) *attempts_out = attempt;
        if (result == RetryOutcome::Done) return RetryEnd::Done;
        if (result == RetryOutcome::Stop) return RetryEnd::Aborted;
        if (attempt == max_attempts) break;
        if (hooks.sleep_ms && plan.interval_ms > 0) hooks.sleep_ms(hooks.ctx, plan.interval_ms);
    }
    return RetryEnd::Exhausted;
}

}  // namespace mgs
