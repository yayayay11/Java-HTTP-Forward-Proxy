package com.proxy.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON 工具：只覆盖本项目的管理 API 需求，避免引入第三方库。
 *
 * 支持：对象 / 数组 / 字符串 / 数字 / true / false / null 的序列化与解析。
 * 不支持 Unicode 转义序列的解码（形如反斜杠 u 加四位十六进制），如需完整实现请换用 Jackson/Gson。
 */
public final class JsonUtil {

    private JsonUtil() {}

    // ====== 序列化 ======

    /** 把字符串转成合法的 JSON 字符串字面量（含首尾双引号）。 */
    public static String q(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** key/value 交替传入，构造 JSON 对象；value 为 null 时输出 null。 */
    public static String obj(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (i > 0) sb.append(',');
            sb.append(q(String.valueOf(kv[i]))).append(':').append(value(kv[i + 1]));
        }
        return sb.append('}').toString();
    }

    /** 直接拼接已经是 JSON 片段的字符串数组。 */
    public static String arr(String... jsonValues) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < jsonValues.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(jsonValues[i]);
        }
        return sb.append(']').toString();
    }

    /** 把 List 按 JSON 数组输出，元素应为已序列化的 JSON 片段。 */
    public static String arrOf(List<String> jsonValues) {
        return arr(jsonValues.toArray(new String[0]));
    }

    private static String value(Object v) {
        if (v == null) return "null";
        if (v instanceof String) return (String) v; // 调用方自行用 q() 包裹
        if (v instanceof Boolean || v instanceof Number) return String.valueOf(v);
        return q(String.valueOf(v));
    }

    // ====== 解析 ======

    /** 解析 JSON 文本，返回 Map / List / String / Long / Double / Boolean / null。 */
    public static Object parse(String text) {
        if (text == null) return null;
        Parser p = new Parser(text);
        Object v = p.readValue();
        p.skipWs();
        if (!p.eof()) throw new IllegalArgumentException("Trailing content at index " + p.pos);
        return v;
    }

    /** 解析为扁平字符串 Map（管理 API 的请求体足够简单）。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) {
        Object v = parse(text);
        if (!(v instanceof Map)) throw new IllegalArgumentException("Expected JSON object");
        return (Map<String, Object>) v;
    }

    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) { this.s = s; }

        boolean eof() { return pos >= s.length(); }
        void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }
        private char peek() {
            skipWs();
            if (eof()) throw new IllegalArgumentException("Unexpected end of JSON");
            return s.charAt(pos);
        }

        Object readValue() {
            char c = peek();
            switch (c) {
                case '{': return readObject();
                case '[': return readArray();
                case '"': return readString();
                case 't': expect("true");  return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null");  return null;
                default:
                    if (c == '-' || Character.isDigit(c)) return readNumber();
                    throw new IllegalArgumentException("Unexpected char '" + c + "' at index " + pos);
            }
        }

        private Map<String, Object> readObject() {
            pos++; // {
            Map<String, Object> m = new LinkedHashMap<>();
            skipWs();
            if (peek() == '}') { pos++; return m; }
            while (true) {
                if (peek() != '"') throw new IllegalArgumentException("Expected key at index " + pos);
                String key = readString();
                if (peek() != ':') throw new IllegalArgumentException("Expected ':' at index " + pos);
                pos++;
                m.put(key, readValue());
                char sep = peek();
                pos++;
                if (sep == '}') break;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or '}' at index " + (pos - 1));
            }
            return m;
        }

        private List<Object> readArray() {
            pos++; // [
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek() == ']') { pos++; return list; }
            while (true) {
                list.add(readValue());
                char sep = peek();
                pos++;
                if (sep == ']') break;
                if (sep != ',') throw new IllegalArgumentException("Expected ',' or ']' at index " + (pos - 1));
            }
            return list;
        }

        private String readString() {
            pos++; // "
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) throw new IllegalArgumentException("Dangling escape");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"':  sb.append('"');  break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/');  break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        default: throw new IllegalArgumentException("Unsupported escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Number readNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            boolean isDouble = false;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isDouble = true;
                pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isDouble = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            String n = s.substring(start, pos);
            try {
                return isDouble ? Double.valueOf(n) : Long.valueOf(n);
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("Bad number: " + n);
            }
        }

        private void expect(String literal) {
            if (!s.regionMatches(pos, literal, 0, literal.length())) {
                throw new IllegalArgumentException("Expected '" + literal + "' at index " + pos);
            }
            pos += literal.length();
        }
    }
}
