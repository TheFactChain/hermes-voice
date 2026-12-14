package com.hermesvoice.app.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Cleans assistant text for pleasant Russian TTS and splits long replies into natural chunks. */
public final class TextSpeechUtils {
    private static final Pattern CODE_BLOCK_RE = Pattern.compile("```[\\s\\S]*?```");
    private static final Pattern INLINE_CODE_RE = Pattern.compile("`([^`]+)`");
    private static final Pattern MD_LINK_RE = Pattern.compile("\\[([^\\]]+)\\]\\([^)]+\\)");
    private static final Pattern HTML_TAG_RE = Pattern.compile("<[^>]+>");
    private static final Pattern URL_RE = Pattern.compile("https?://\\S+");
    private static final Pattern MD_STYLE_RE = Pattern.compile("[*_~#>]+");
    private static final Pattern ARROW_RE = Pattern.compile("\\s*(?:->|=>|<-|[\\u2190-\\u2199\\u21D0-\\u21D9])\\s*");
    private static final Pattern BULLET_RE = Pattern.compile("(?m)^\\s*[-•*]+\\s+");
    private static final Pattern MULTI_WS_RE = Pattern.compile("\\s+");
    // Note: Android ART throws IllegalArgumentException on Pattern.UNICODE_CHARACTER_CLASS; use explicit Unicode boundary instead.
    private static final Pattern ABBREV_END_RE = Pattern.compile(
        "(?<![\\p{L}\\p{N}])(?:т\\.д|т\\.е|т\\.п|и\\s+т\\.д|и\\s+т\\.п|г|гг|руб|коп|мин|сек|ч|ул|д|кв|стр|рис|гл|п|см|др|пр|им|обл|р-н|тыс|млн|млрд)$",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );

    private TextSpeechUtils() {}

    public static String cleanForSpeech(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String t = raw.replace("\r\n", "\n").replace("\r", "\n");
        t = CODE_BLOCK_RE.matcher(t).replaceAll(" блок кода. ");
        t = MD_LINK_RE.matcher(t).replaceAll("$1");
        t = INLINE_CODE_RE.matcher(t).replaceAll("$1");
        t = HTML_TAG_RE.matcher(t).replaceAll(" ");
        t = URL_RE.matcher(t).replaceAll(" ");
        t = BULLET_RE.matcher(t).replaceAll("");
        t = ARROW_RE.matcher(t).replaceAll(", ");
        t = MD_STYLE_RE.matcher(t).replaceAll("");
        t = t.replace("&nbsp;", " ")
             .replace("&amp;", " и ")
             .replace("&lt;", " ")
             .replace("&gt;", " ")
             .replace("&quot;", "\"");
        // Strip surrogate pairs (emojis) so TTS does not read awkward symbol descriptions.
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isSurrogate(c)) continue;
            if (c == '\n') {
                sb.append(". ");
            } else {
                sb.append(c);
            }
        }
        String out = MULTI_WS_RE.matcher(sb.toString()).replaceAll(" ").trim();
        out = out.replace("..", ".").replace(". .", ".").replace(".,", ",");
        if (out.startsWith(". ")) out = out.substring(2).trim();
        if (out.length() > 2800) out = out.substring(0, 2800).trim();
        return out;
    }

    /**
     * Splits cleaned text into natural Russian TTS chunks.
     * The first chunk stays shorter (firstChunkMax) to minimize time-to-first-audio.
     */
    public static List<String> splitIntoChunks(String cleaned, int firstChunkMax, int nextChunkMax) {
        List<String> out = new ArrayList<String>();
        if (cleaned == null) return out;
        String t = cleaned.trim();
        if (t.isEmpty()) return out;

        List<String> sentences = splitSentences(t);
        StringBuilder cur = new StringBuilder();
        int limit = Math.max(60, firstChunkMax);
        for (String s : sentences) {
            if (s.length() > limit) {
                if (cur.length() > 0) {
                    out.add(cur.toString().trim());
                    cur.setLength(0);
                    limit = Math.max(80, nextChunkMax);
                }
                for (String piece : splitLongSentence(s, limit)) {
                    out.add(piece);
                    limit = Math.max(80, nextChunkMax);
                }
                continue;
            }
            if (cur.length() > 0 && cur.length() + 1 + s.length() > limit) {
                out.add(cur.toString().trim());
                cur.setLength(0);
                limit = Math.max(80, nextChunkMax);
            }
            if (cur.length() > 0) cur.append(' ');
            cur.append(s);
        }
        if (cur.length() > 0) {
            out.add(cur.toString().trim());
        }
        return out;
    }

    private static List<String> splitSentences(String t) {
        List<String> out = new ArrayList<String>();
        int start = 0;
        int n = t.length();
        for (int i = 0; i < n; i++) {
            char c = t.charAt(i);
            if (c != '.' && c != '!' && c != '?') continue;
            if (i + 1 < n && t.charAt(i + 1) != ' ') continue;
            if (c == '.') {
                String before = t.substring(start, i).trim();
                if (ABBREV_END_RE.matcher(before).find()) continue;
                // Avoid splitting inside numbers like "15.05" or short initials "А."
                if (before.length() >= 1 && before.length() <= 2) continue;
            }
            String sent = t.substring(start, i + 1).trim();
            if (!sent.isEmpty()) out.add(sent);
            start = i + 1;
            while (start < n && t.charAt(start) == ' ') start++;
        }
        if (start < n) {
            String tail = t.substring(start).trim();
            if (!tail.isEmpty()) out.add(tail);
        }
        return out;
    }

    private static List<String> splitLongSentence(String s, int limit) {
        List<String> out = new ArrayList<String>();
        String rem = s.trim();
        while (rem.length() > limit) {
            int cut = findBreak(rem, limit);
            out.add(rem.substring(0, cut).trim());
            rem = rem.substring(cut).trim();
        }
        if (!rem.isEmpty()) out.add(rem);
        return out;
    }

    private static int findBreak(String s, int limit) {
        int minBreak = Math.max(20, limit / 2);
        for (int i = limit; i >= minBreak; i--) {
            char c = s.charAt(i - 1);
            if (c == ',' || c == ';' || c == ':' || c == '—' || c == '-') return i;
        }
        for (int i = limit; i >= minBreak; i--) {
            if (s.charAt(i - 1) == ' ') return i;
        }
        return limit;
    }

    public static String formatEdgeRate(float speed) {
        float clamped = Math.max(0.75f, Math.min(1.5f, speed));
        int pct = Math.round((clamped - 1.0f) * 100.0f);
        return String.format(Locale.US, "%+d%%", pct);
    }
}
