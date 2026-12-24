mgs-meta shared test vectors (schema mgs-meta/2 and legacy mgs-meta/1)
======================================================================
Pure data. Both the Java JVM tests (MetaVectorsTest) and the host C++ tests
(sidecar_v2) use the same fixtures. Preserve whitespace in the byte-limit cases.

All 64-hex values use the same sample digest:
a3f5c9e1b2d4f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f

Round-trip (parse -> format) vectors: canonical format output MUST equal the
file text byte for byte (single line, trailing LF, key order per spec 4.1).
- v2_min.json               minimal valid v2 (image, mtime only, generator java)
- v2_full_image.json        full image: taken/takenLocal/tz (takenMs 1714538096000 = wall
                            2024-05-01 12:34:56 - 480min), media, embedded.exif + gps,
                            xmpPresent, icc*, gallery (dateTaken/mixedDateTime synced)
- v2_full_video.json        full video: media.durationMs/rot, embedded.mp4, gallery;
                            takenMs 1635861702000 (UTC), tzOffsetMinutes=0,
                            takenLocal "2021-11-02 14:01:42" (UTC wall)
- v1_time_only.json         mgs-meta/1 time-only (spec 12.1 sample)
- v1_no_sha.json            mgs-meta/1 without sha/length: time only, never binds
Parse-only vectors (round-trip output is normalized, assertions in test):
- v2_numbers_as_strings.json  mtimeMs/takenMs/writtenAtMs given as JSON numbers
- v2_dup_key.json              duplicate "length": first key wins (123)
- v2_float_preserve_input.json  mixed string doubles/ints (formatting: 72 / 1.8 / 31.2304)
- v2_extreme.json              emoji, quotes, backslash, LF, U+2028 in gallery strings
- v2_schema_late_padded.json   schema key after 600 bytes of filler, 32768 bytes exact
- v2_size_32768.json           padded to exactly 32768 bytes (accepted)
- v2_size_32769.json           padded to 32769 bytes (invalid_size)
- nonascii_paths.json          non-ASCII path layout vector (paths never enter JSON)
Bad input vectors (parse must reject; nothing may be restored):
- v2_bad_json.json             truncated JSON -> INVALID_JSON
- v2_bad_schema.json           schema mgs-meta/9 -> UNKNOWN_SCHEMA
- v2_bad_length_negative.json  length -1 -> INVALID_FIELD
- v2_bad_sha256.json           sha256 not 64 hex -> INVALID_FIELD
- v2_bad_orientation.json      media.orientation 9 -> INVALID_FIELD
- v2_bad_gps_lat.json          gps.lat 91 -> INVALID_FIELD
- v2_bad_kind.json             kind audio -> INVALID_FIELD
- v2_bad_taken_range.json      takenMs out of plausible range -> INVALID_FIELD
- v2_bad_length_large.json     length 9007199254740993 (> 2^53) -> INVALID_FIELD
- v2_bad_exif_make_5000.json   exif.make 5000 bytes > 512 -> INVALID_FIELD
- v2_bad_raw_numbers.json      mtimeMs 1704170096.5 (float ms) -> INVALID_FIELD
- v2_bad_offset.json            tzOffsetMinutes 900 (outside [-840,840]) -> INVALID_FIELD
v1 expectations:
- v1_time_only.json parses OK with kind=image, tz=480, mtime/taken 1699000000000
- v1_previous_expected.json    v1 baseline merged into a v2 (previousSchema=mgs-meta/1),
                               canonical bytes when written with writtenAtMs 1704170100000
                               and generator java/1.0 (mtime/taken kept from v1; tz 480 ->
                               takenLocal "2023-11-03 16:26:40" = renderUTC(takenMs+tz*60000))
Time vectors (shared data for spec 4.7 / 12.1, consumed by MetaTimeComputeTest and the
host C++ time tests; both sides assert every expected field):
Format: {"id","deviceTimeZone","input":{kind,fileName,exif,mp4,gallery},
         "expected":{takenMs,takenSource,takenLocal,tzOffsetMinutes}}.
A null expected field means "must not be written"; takenMs is a decimal string like the
sidecar; tzOffsetMinutes is a JSON number or null (absent). D is fixed by the vector
(Java TimeZone.getDefault() in tests; C++ TZ/offset override), never the machine zone.
- time_exif_no_offset_cn.json               TV1 EXIF wall 2024:05:01 12:34:56, no Offset,
                                            D Asia/Shanghai -> 1714538096000 / 480 / wall
                                            (assert != 1714566896000, the wall-as-UTC error)
- time_exif_offset_plus09.json              TV2 same wall + offsetTimeOriginal +09:00,
                                            D Asia/Shanghai -> 1714534496000 / 540 / wall
- time_filename_local_cn.json               TV3 IMG_20230501_123456.jpg, D Asia/Shanghai
                                            -> 1682915696000 / no tz / 2023-05-01 12:34:56
- time_gallery_epoch.json                   TV4 gallery.dateTakenMs 1704170096000,
                                            D Asia/Shanghai -> same / no tz / 2024-01-02 12:34:56
- time_mp4_utc.json                         TV5 mp4 creationTime 2021-11-02T14:01:42Z,
                                            D Asia/Shanghai -> 1635861702000 / 0 / UTC wall
- time_exif_no_offset_dst_overlap_ny.json   TV6 NY fall-back overlap 2024-11-03 01:30:00
                                            -> 1730611800000 / -240 (earlier UTC) / wall
- time_exif_no_offset_dst_gap_ny.json       TV7 NY spring gap 2024-03-10 02:30:00 -> none
- time_exif_bad_offset.json                 TV8 offsetTimeOriginal +15:00 -> none (fail-closed)
