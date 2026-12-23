cmake_minimum_required(VERSION 3.22)
project(mgsnative C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# TLS/DNS hook probes were the M2 investigation path; they are not part of
# the read-only engine and are compiled out unless explicitly requested.
option(MGS_ENABLE_HOOK_PROBES "Compile TLS/DNS hook probes" OFF)

add_library(mgsnative SHARED
        mgs_native.cpp
        elf_symbols.cpp
        elf_dynsym.cpp
        json_lite.cpp
        guard.cpp
        frb_hook.cpp
        dav.cpp
        journal.cpp
        scanner.cpp
        queue.cpp
        upload_self_drive.cpp
        restore.cpp
        download_queue.cpp
        status_server.cpp
        maps_base.cpp
        sqlite_ro.cpp
        ro_snapshot.cpp
        event_watcher.cpp
        text_rewrite.cpp
        probe_suite.cpp
        trash_watcher.cpp
        meta_snapshot.cpp
        exif_writer.cpp
        sidecar_v2.cpp        # mgs-meta/2 sidecar encode/parse/probe/state
        meta_backfill.cpp     # mgs-meta/2 remote backfill worker
        slim_ledger.cpp
        slim_engine.cpp
        heif_exif.cpp
        media_scan.cpp
        media_time.cpp
        preview_guard.cpp     # P2.9 Xiaomi-native preview upload guard
        preview_cloud.cpp     # P2.9 .mgs-previews cloud mirror (both directions)
        got_hook.cpp          # P3.0 GOT-slot infrastructure
        orig_open_hook.cpp    # P3.1 open/openat transparent original restore
        video_play_probe.cpp  # P3.3 read-only video probe
        third_party/xz-embedded/xz_crc32.c
        third_party/xz-embedded/xz_crc64.c
        third_party/xz-embedded/xz_dec_bcj.c
        third_party/xz-embedded/xz_dec_lzma2.c
        third_party/xz-embedded/xz_dec_stream.c)

target_compile_definitions(mgsnative PRIVATE MGS_ENABLE_HOOK_PROBES=$<BOOL:${MGS_ENABLE_HOOK_PROBES}>)

# t16 F6: sidecar generator.version comes from the app's versionName. Read it
# from app's build.gradle.kts at configure time; a missing/unreadable value
# falls back to "1.0" (documented deviation in native-report.md).
set(MGS_APP_VERSION "1.0")
set(_mgs_gradle "${CMAKE_CURRENT_SOURCE_DIR}/../../../build.gradle.kts")
if(EXISTS "${_mgs_gradle}")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${_mgs_gradle}")
    file(READ "${_mgs_gradle}" _mgs_gradle_text)
    string(REGEX MATCH "versionName[ \t]*=[ \t]*\"([^\"]+)\"" _mgs_version_match "${_mgs_gradle_text}")
    if(CMAKE_MATCH_1)
        set(MGS_APP_VERSION "${CMAKE_MATCH_1}")
    endif()
endif()
message(STATUS "mgsnative generator version: ${MGS_APP_VERSION}")
target_compile_definitions(mgsnative PRIVATE MGS_APP_VERSION="${MGS_APP_VERSION}")
target_include_directories(mgsnative PRIVATE third_party/xz-embedded)
target_link_libraries(mgsnative log dl android mediandk)
