package com.ahmed.routerai;

/** Strict pure-Java JSON validator (no Android dependencies).
 *  Rejects unclosed strings, raw control characters in strings,
 *  invalid escapes, trailing commas, malformed numbers/literals,
 *  and any trailing content. It never modifies the payload. */
public final class JsonCheck {
    private final String s;
    private int i;
    private JsonCheck(String s) { this.s = s; }

    public static boolean isValid(String s) {
        if (s == null) return false;
        JsonCheck p = new JsonCheck(s);
        try {
            p.ws();
            if (!p.value(0)) return false;
            p.ws();
            return p.i == p.s.length();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void ws() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
            else break;
        }
    }
    private boolean eat(char c) {
        if (i < s.length() && s.charAt(i) == c) { i++; return true; }
        return false;
    }
    private boolean value(int depth) {
        if (depth > 512 || i >= s.length()) return false;
        char c = s.charAt(i);
        if (c == '{') return object(depth);
        if (c == '[') return array(depth);
        if (c == '"') return string();
        if (c == 't') return literal("true");
        if (c == 'f') return literal("false");
        if (c == 'n') return literal("null");
        return number();
    }
    private boolean object(int depth) {
        i++; ws();
        if (eat('}')) return true;
        while (true) {
            ws();
            if (!string()) return false;
            ws();
            if (!eat(':')) return false;
            ws();
            if (!value(depth + 1)) return false;
            ws();
            if (eat('}')) return true;
            if (!eat(',')) return false;
        }
    }
    private boolean array(int depth) {
        i++; ws();
        if (eat(']')) return true;
        while (true) {
            ws();
            if (!value(depth + 1)) return false;
            ws();
            if (eat(']')) return true;
            if (!eat(',')) return false;
        }
    }
    private boolean string() {
        if (!eat('"')) return false;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return true;
            if (c < 0x20) return false;
            if (c == '\\') {
                if (i >= s.length()) return false;
                char e = s.charAt(i++);
                if ("\"\\/bfnrt".indexOf(e) >= 0) continue;
                if (e == 'u') {
                    if (i + 4 > s.length()) return false;
                    for (int k = 0; k < 4; k++) {
                        char h = s.charAt(i++);
                        boolean hex = (h >= '0' && h <= '9') || (h >= 'a' && h <= 'f') || (h >= 'A' && h <= 'F');
                        if (!hex) return false;
                    }
                    continue;
                }
                return false;
            }
        }
        return false;
    }
    private boolean literal(String lit) {
        if (s.regionMatches(i, lit, 0, lit.length())) { i += lit.length(); return true; }
        return false;
    }
    private boolean number() {
        int start = i;
        eat('-');
        if (i >= s.length()) return false;
        char c = s.charAt(i);
        if (c == '0') i++;
        else if (c >= '1' && c <= '9') { while (i < s.length() && Character.isDigit(s.charAt(i))) i++; }
        else return false;
        if (eat('.')) {
            if (i >= s.length() || !Character.isDigit(s.charAt(i))) return false;
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        }
        if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            i++;
            if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
            if (i >= s.length() || !Character.isDigit(s.charAt(i))) return false;
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        }
        return i > start;
    }
}
