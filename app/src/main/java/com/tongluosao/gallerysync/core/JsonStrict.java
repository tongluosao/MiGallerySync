package com.tongluosao.gallerysync.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict recursive-descent JSON parser (RFC 8259 subset used by mgs-meta/2 sidecars).
 *
 * <p>Why not org.json: JVM unit tests have no Android runtime; why not indexOf scanning
 * (the old RemoteMeta v1 approach): it cannot tell nesting, escapes, duplicate keys or
 * trailing garbage. Values: {@code Map<String,Object>} (LinkedHashMap, insertion order,
 * first key wins on duplicates), {@code List<Object>}, {@code String}, {@code Long}
 * (integer tokens with |v| &lt; 2^53), {@code Double} (other numbers), {@code Boolean}, {@code null}.
 */
public final class JsonStrict {

    /** Numbers beyond 2^53 are not exactly representable in the C++ json_lite double; reject. */
    public static final long MAX_SAFE_INT = 9007199254740992L;
    public static final int MAX_DEPTH = 32;
    public static final int MAX_STRING = 64 * 1024;

    private final String mText;
    private int mPos;

    private JsonStrict(String text) {
        mText = text;
    }

    /** Parse a complete JSON document; any syntax error or trailing garbage throws. */
    public static Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("null json");
        }
        JsonStrict p = new JsonStrict(text);
        p.skipWs();
        Object value = p.readValue(0);
        p.skipWs();
        if (p.mPos != text.length()) {
            throw new IllegalArgumentException("trailing garbage at " + p.mPos);
        }
        return value;
    }

    /** Decode UTF-8 strictly (rejects malformed sequences) and parse. */
    public static Object parseUtf8(byte[] raw) {
        if (raw == null) {
            throw new IllegalArgumentException("null bytes");
        }
        java.nio.charset.CharsetDecoder decoder = java.nio.charset.StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        try {
            String text = decoder.decode(java.nio.ByteBuffer.wrap(raw)).toString();
            if (text.startsWith("\uFEFF")) {
                throw new IllegalArgumentException("bom");
            }
            return parse(text);
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IllegalArgumentException("bad utf-8", e);
        }
    }

    private Object readValue(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("too deep");
        }
        if (mPos >= mText.length()) {
            throw new IllegalArgumentException("unexpected end");
        }
        char c = mText.charAt(mPos);
        switch (c) {
            case '{':
                return readObject(depth);
            case '[':
                return readArray(depth);
            case '"':
                return readString();
            case 't':
                expect("true");
                return Boolean.TRUE;
            case 'f':
                expect("false");
                return Boolean.FALSE;
            case 'n':
                expect("null");
                return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return readNumber();
                }
                throw new IllegalArgumentException("unexpected '" + c + "' at " + mPos);
        }
    }

    private Map<String, Object> readObject(int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        mPos++; // {
        skipWs();
        if (peek() == '}') {
            mPos++;
            return out;
        }
        while (true) {
            skipWs();
            if (peek() != '"') {
                throw new IllegalArgumentException("expected key at " + mPos);
            }
            String key = readString();
            skipWs();
            if (peek() != ':') {
                throw new IllegalArgumentException("expected ':' at " + mPos);
            }
            mPos++;
            skipWs();
            Object value = readValue(depth + 1);
            if (!out.containsKey(key)) {
                out.put(key, value);
            }
            skipWs();
            char c = peek();
            if (c == ',') {
                mPos++;
                continue;
            }
            if (c == '}') {
                mPos++;
                return out;
            }
            throw new IllegalArgumentException("expected ',' or '}' at " + mPos);
        }
    }

    private List<Object> readArray(int depth) {
        List<Object> out = new ArrayList<>();
        mPos++; // [
        skipWs();
        if (peek() == ']') {
            mPos++;
            return out;
        }
        while (true) {
            skipWs();
            out.add(readValue(depth + 1));
            skipWs();
            char c = peek();
            if (c == ',') {
                mPos++;
                continue;
            }
            if (c == ']') {
                mPos++;
                return out;
            }
            throw new IllegalArgumentException("expected ',' or ']' at " + mPos);
        }
    }

    private String readString() {
        mPos++; // opening quote
        StringBuilder out = new StringBuilder();
        while (true) {
            if (mPos >= mText.length()) {
                throw new IllegalArgumentException("unterminated string");
            }
            char c = mText.charAt(mPos++);
            if (c == '"') {
                return out.toString();
            }
            if (c < 0x20) {
                throw new IllegalArgumentException("control char in string");
            }
            if (c != '\\') {
                out.append(c);
                if (out.length() > MAX_STRING) {
                    throw new IllegalArgumentException("string too long");
                }
                continue;
            }
            if (mPos >= mText.length()) {
                throw new IllegalArgumentException("unterminated escape");
            }
            char e = mText.charAt(mPos++);
            switch (e) {
                case '"': out.append('"'); break;
                case '\\': out.append('\\'); break;
                case '/': out.append('/'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'u':
                    if (mPos + 4 > mText.length()) {
                        throw new IllegalArgumentException("bad \\u escape");
                    }
                    int code = 0;
                    for (int i = 0; i < 4; i++) {
                        int digit = Character.digit(mText.charAt(mPos + i), 16);
                        if (digit < 0) {
                            throw new IllegalArgumentException("bad \\u escape");
                        }
                        code = (code << 4) | digit;
                    }
                    mPos += 4;
                    out.append((char) code);
                    break;
                default:
                    throw new IllegalArgumentException("bad escape \\" + e);
            }
            if (out.length() > MAX_STRING) {
                throw new IllegalArgumentException("string too long");
            }
        }
    }

    private Object readNumber() {
        int start = mPos;
        if (peek() == '-') {
            mPos++;
        }
        int digitsStart = mPos;
        while (mPos < mText.length() && Character.isDigit(mText.charAt(mPos))) {
            mPos++;
        }
        if (mPos == digitsStart) {
            throw new IllegalArgumentException("bad number at " + start);
        }
        boolean fractional = false;
        if (peek() == '.') {
            fractional = true;
            mPos++;
            int fracStart = mPos;
            while (mPos < mText.length() && Character.isDigit(mText.charAt(mPos))) {
                mPos++;
            }
            if (mPos == fracStart) {
                throw new IllegalArgumentException("bad fraction at " + start);
            }
        }
        if (peek() == 'e' || peek() == 'E') {
            fractional = true;
            mPos++;
            if (peek() == '+' || peek() == '-') {
                mPos++;
            }
            int expStart = mPos;
            while (mPos < mText.length() && Character.isDigit(mText.charAt(mPos))) {
                mPos++;
            }
            if (mPos == expStart) {
                throw new IllegalArgumentException("bad exponent at " + start);
            }
        }
        String token = mText.substring(start, mPos);
        if (!fractional) {
            try {
                long value = Long.parseLong(token);
                if (value >= -MAX_SAFE_INT && value <= MAX_SAFE_INT) {
                    return Long.valueOf(value);
                }
            } catch (NumberFormatException ignored) {
                // fall through to double
            }
        }
        return Double.valueOf(token);
    }

    private void expect(String word) {
        if (!mText.startsWith(word, mPos)) {
            throw new IllegalArgumentException("expected " + word + " at " + mPos);
        }
        mPos += word.length();
    }

    private char peek() {
        return mPos < mText.length() ? mText.charAt(mPos) : '\0';
    }

    private void skipWs() {
        while (mPos < mText.length()) {
            char c = mText.charAt(mPos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                mPos++;
            } else {
                break;
            }
        }
    }

    // ------------------------------------------------------------------ writer

    /** Escape a string per spec: only ", \\ and control chars (<0x20) become \\u00XX; other Unicode stays UTF-8. */
    public static void appendString(StringBuilder out, String value) {
        MetaJson.appendString(out, value);
    }
}
