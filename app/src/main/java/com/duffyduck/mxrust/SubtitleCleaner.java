package com.duffyduck.mxrust;

/** Sanitizes ASS/SSA subtitle text for plain-text display.
 *  Drawing-mode vector shapes ({\p1}m 0 0 l ...{\p0}) and override tags
 *  must never be shown as literal text. Pure Java, unit-testable. */
public final class SubtitleCleaner {
    private SubtitleCleaner() {}

    public static String clean(String text) {
        if (text == null) return "";
        String s = text;
        // Drawing mode inside override blocks: {\p1}coords{\p0}, also combined
        // tags like {\an8\pos(10,10)\p1}coords{\p0}. Drop coords entirely.
        s = s.replaceAll("(?s)\\{[^}]*\\\\p[1-9][^}]*\\}.*?(\\{[^}]*\\\\p0[^}]*\\}|$)", "");
        // Bare drawing tags (some parsers strip the braces first).
        s = s.replaceAll("(?s)\\\\p[1-9](?![0-9]).*?(\\\\p0(?![0-9])|$)", "");
        // Remaining override tags {\pos(...)}, {\an8}, {\fad(..)} etc.
        s = s.replaceAll("\\{[^}]*\\}", "");
        s = s.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ");
        // Drop leftover pure drawing-coordinate lines, e.g.
        // "m 0 0 m 151 9 l 155 14 l 200 20" with no dialogue.
        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n", -1)) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.matches("(?i)[mlbsc](\\s+-?\\d+(\\.\\d+)?)+(\\s+[mlbsc](\\s+-?\\d+(\\.\\d+)?)+)*")) continue;
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString().trim();
    }
}
