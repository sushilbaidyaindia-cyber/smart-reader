package com.sushilbaidyaindia.smartreader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Drama mode: a play written as "Name: (how) speech" lines is read with one AI Studio voice per character.
 * The characters are found by rules (no Gemini needed); Gemini is asked only for the gender of each name.
 * Settings of one book live in the preference "drama_<bookId>" as JSON:
 * {"on":true, "names":[..], "narr":{"v":"","s":""}, "c":{"name":{"v":"Puck","s":""}}}
 */
final class Drama {
    private Drama() { }

    private static final String[] STAGE = {"অ্যাকশন", "অ্যাকশান", "একশন", "স্থান", "দৃশ্য", "চরিত্র", "নেপথ্য", "মঞ্চ",
            "পটভূমি", "আবহ", "সংগীত", "Scene", "Action", "Setting"};

    private static final String[] FEMALE = {"Zephyr", "Kore", "Leda", "Aoede", "Callirrhoe", "Autonoe", "Despina", "Erinome",
            "Laomedeia", "Achernar", "Gacrux", "Pulcherrima", "Vindemiatrix", "Sulafat"};
    private static final String[] MALE_POOL = {"Charon", "Puck", "Fenrir", "Orus", "Algenib", "Iapetus", "Enceladus", "Umbriel",
            "Algieba", "Rasalgethi", "Alnilam", "Schedar", "Achird", "Zubenelgenubi", "Sadachbia", "Sadaltager"};
    private static final String[] FEMALE_POOL = {"Kore", "Leda", "Aoede", "Callirrhoe", "Autonoe", "Despina", "Erinome",
            "Laomedeia", "Achernar", "Gacrux", "Pulcherrima", "Vindemiatrix", "Sulafat", "Zephyr"};

    static boolean isFemale(String voice) {
        for (String f : FEMALE) if (f.equals(voice)) return true;
        return false;
    }

    // ------------------------------------------------------------------ settings
    static JSONObject config(SharedPreferences p, long docId) {
        try {
            String s = p.getString("drama_" + docId, "");
            return s.isEmpty() ? null : new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    static void save(SharedPreferences p, long docId, JSONObject cfg) {
        p.edit().putString("drama_" + docId, cfg.toString()).apply();
    }

    static boolean on(SharedPreferences p, long docId) {
        JSONObject c = config(p, docId);
        return c != null && c.optBoolean("on");
    }

    /** {voice, style} of a character (who == null: the narrator who reads scene and action lines) */
    static String[] voiceFor(SharedPreferences p, JSONObject cfg, String who) {
        String v = "", s = "";
        try {
            JSONObject o = who == null ? cfg.optJSONObject("narr") : (cfg.optJSONObject("c") == null ? null : cfg.optJSONObject("c").optJSONObject(who));
            if (o != null) {
                v = o.optString("v", "");
                s = o.optString("s", "");
            }
        } catch (Throwable ignored) { }
        if (v.isEmpty()) v = p.getString("g_voice", GeminiTts.DEFAULT_VOICE);
        if (who == null && s.isEmpty()) s = p.getString("g_style", "");
        return new String[]{v, s};
    }

    static void setVoice(JSONObject cfg, String who, String voice) {
        try {
            if (who == null) {
                JSONObject n = cfg.optJSONObject("narr");
                if (n == null) n = new JSONObject();
                n.put("v", voice);
                cfg.put("narr", n);
            } else {
                JSONObject cs = cfg.optJSONObject("c");
                if (cs == null) cs = new JSONObject();
                JSONObject o = cs.optJSONObject(who);
                if (o == null) o = new JSONObject();
                o.put("v", voice);
                cs.put(who, o);
                cfg.put("c", cs);
            }
        } catch (Throwable ignored) { }
    }

    // ------------------------------------------------------------------ reading the script
    static final class Plan {
        final List<int[]> sents = new ArrayList<>();
        final List<String> who = new ArrayList<>();
        final List<Integer> body = new ArrayList<>();
        final List<Integer> line = new ArrayList<>();
        final List<String> hint = new ArrayList<>();
    }

    private static final class Ln {
        int start, end, body;
        String who, hint;
        boolean labeled;
    }

    private static boolean okLabel(String l) {
        if (l.isEmpty() || l.length() > 30) return false;
        for (int i = 0; i < l.length(); i++) {
            if ("।!?,.()\"“”‘’;".indexOf(l.charAt(i)) >= 0) return false;
        }
        return l.split("\\s+").length <= 4;
    }

    private static boolean isStage(String l) {
        for (String s : STAGE) if (l.startsWith(s)) return true;
        return false;
    }

    private static boolean keepsLabel(String l) {
        return l.startsWith("দৃশ্য") || l.startsWith("চরিত্র") || l.startsWith("Scene");
    }

    private static int colonAt(String s, int o) {
        for (int i = o; i < s.length() && i < o + 40; i++) {
            char c = s.charAt(i);
            if (c == ':' || c == '：') return i;
            if (c == '।' || c == '!' || c == '?') return -1;
        }
        return -1;
    }

    private static boolean bullet(String s, int o) {
        if (o + 1 >= s.length()) return false;
        char c = s.charAt(o);
        return (c == '*' || c == '•' || c == '-' || c == '–') && s.charAt(o + 1) == ' ';
    }

    /** a label can be shorter than the cast name ("কাকু" for "কনেপক্ষের কাকু") */
    static String canon(JSONArray names, String label) {
        if (names == null || label.length() < 2) return null;
        for (int i = 0; i < names.length(); i++) if (names.optString(i).equals(label)) return label;
        for (int i = 0; i < names.length(); i++) {
            String n = names.optString(i);
            if (n.contains(label) || label.contains(n)) return n;
        }
        return null;
    }

    private static List<Ln> lines(String t, JSONArray names) {
        List<Ln> out = new ArrayList<>();
        int pos = 0;
        String cur = null;
        while (pos <= t.length()) {
            int nl = t.indexOf('\n', pos);
            int end = nl < 0 ? t.length() : nl;
            Ln l = new Ln();
            l.start = pos;
            l.end = end;
            l.body = pos;
            String s = t.substring(pos, end);
            int o = 0;
            while (o < s.length() && Character.isWhitespace(s.charAt(o))) o++;
            if (o < s.length()) {
                if (bullet(s, o)) {
                    l.labeled = true;
                    cur = null;
                    l.body = pos + o + 2;
                } else {
                    int col = colonAt(s, o);
                    if (col > o) {
                        String label = s.substring(o, col).trim();
                        if (okLabel(label)) {
                            int r = col + 1;
                            while (r < s.length() && Character.isWhitespace(s.charAt(r))) r++;
                            if (isStage(label)) {
                                l.labeled = true;
                                cur = null;
                                l.body = keepsLabel(label) ? pos + o : pos + r;
                            } else {
                                String cn = canon(names, label);
                                if (cn != null) {
                                    l.labeled = true;
                                    cur = cn;
                                    if (r < s.length() && (s.charAt(r) == '(' || s.charAt(r) == '（')) {
                                        int close = -1;
                                        for (int i = r + 1; i < s.length() && i < r + 90; i++) {
                                            if (s.charAt(i) == ')' || s.charAt(i) == '）') { close = i; break; }
                                        }
                                        if (close > 0) {
                                            l.hint = s.substring(r + 1, close).trim();
                                            r = close + 1;
                                            while (r < s.length() && Character.isWhitespace(s.charAt(r))) r++;
                                        }
                                    }
                                    l.body = pos + r;
                                }
                            }
                        }
                    }
                }
            }
            l.who = cur;
            out.add(l);
            if (nl < 0) break;
            pos = nl + 1;
        }
        return out;
    }

    static Plan plan(String text, JSONObject cfg) {
        JSONArray names = cfg.optJSONArray("names");
        List<Ln> ls = lines(text, names);
        Plan p = new Plan();
        for (int[] sp : Splitter.sentences(text)) {
            int from = sp[0], b = sp[1];
            for (Ln l : ls) {
                if (l.labeled && l.start > from && l.start < b) {
                    add(p, ls, from, l.start, text);
                    from = l.start;
                }
            }
            add(p, ls, from, b, text);
        }
        return p;
    }

    private static void add(Plan p, List<Ln> ls, int from, int end, String text) {
        while (from < end && Character.isWhitespace(text.charAt(from))) from++;
        if (from >= end) return;
        Ln hit = ls.get(0);
        int li = 0;
        for (int i = 0; i < ls.size(); i++) {
            if (ls.get(i).start <= from) { hit = ls.get(i); li = i; } else break;
        }
        p.sents.add(new int[]{from, end});
        p.who.add(hit.who);
        p.body.add(hit.body);
        p.line.add(li);
        p.hint.add(hit.hint);
    }

    /** last sentence of the chunk starting at 'from': the same line only, about 'limit' letters */
    static int chunkEnd(Plan p, int from, int limit) {
        int n = p.sents.size();
        int end = from;
        int len = 0;
        while (end < n) {
            int[] s = p.sents.get(end);
            len += s[1] - s[0];
            if (len >= limit) break;
            if (end + 1 < n && !p.line.get(end + 1).equals(p.line.get(from))) break;
            end++;
        }
        return Math.min(end, n - 1);
    }

    /** the words to be spoken: without "Name:" and without (stage directions) inside the speech */
    static String spoken(String text, Plan p, int from, int to) {
        int s = Math.max(p.sents.get(from)[0], p.body.get(from));
        int e = p.sents.get(to)[1];
        if (s >= e) return "";
        return text.substring(s, e).replaceAll("[\\(（][^\\)）]{0,120}[\\)）]", " ").replaceAll("\\s+", " ").trim();
    }

    static boolean hasLetter(String t) {
        for (int i = 0; i < t.length(); i++) if (Character.isLetterOrDigit(t.charAt(i))) return true;
        return false;
    }

    // ------------------------------------------------------------------ finding the characters
    /**
     * Reads every page, finds the characters and gives each one a voice.
     * Returns the new settings (drama on), or null when the book has no "Name: speech" lines.
     */
    static JSONObject setup(Context c, Store.Doc d, SharedPreferences prefs, String key, String textModel) throws Exception {
        Store st = Store.get(c);
        Map<String, Integer> count = new LinkedHashMap<>();
        StringBuilder castInfo = new StringBuilder();
        for (int pg = 1; pg <= Math.max(1, d.pages); pg++) {
            String t = st.page(d.id, pg);
            if (t == null) continue;
            for (String s : t.split("\n")) {
                int o = 0;
                while (o < s.length() && Character.isWhitespace(s.charAt(o))) o++;
                if (o >= s.length()) continue;
                boolean bl = bullet(s, o);
                int start = bl ? o + 2 : o;
                int col = colonAt(s, start);
                if (col <= start) continue;
                String label = s.substring(start, col).trim();
                if (!okLabel(label) || isStage(label)) continue;
                Integer old = count.get(label);
                count.put(label, (old == null ? 0 : old) + (bl ? 10 : 1));
                if (bl && castInfo.length() < 1800) castInfo.append(s.trim()).append('\n');
            }
        }
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, Integer> e : count.entrySet()) if (e.getValue() >= 2) names.add(e.getKey());
        List<String> keep = new ArrayList<>();
        for (String n : names) {                         // "কাকু" is only another way to write "কনেপক্ষের কাকু"
            boolean alias = false;
            for (String m : names) if (!m.equals(n) && m.length() > n.length() && m.contains(n)) alias = true;
            if (!alias) keep.add(n);
        }
        if (keep.isEmpty()) return null;
        while (keep.size() > 20) keep.remove(keep.size() - 1);

        Map<String, String> gender = new HashMap<>();
        if (key != null && !key.trim().isEmpty()) {
            String prompt = "Below are the characters of a Bengali play" + (castInfo.length() > 0 ? " with short descriptions" : "")
                    + ". For each character name decide the gender of the person from the name and description. "
                    + "Reply with one line per character in the form name=M or name=F (M male, F female) and nothing else.\n\nNames:\n";
            StringBuilder sb = new StringBuilder(prompt);
            for (String n : keep) sb.append(n).append('\n');
            if (castInfo.length() > 0) sb.append("\nDescriptions:\n").append(castInfo);
            String ans = GeminiTts.ask(key, textModel, sb.toString(), 400);
            for (String line : ans.split("\n")) {
                int eq = line.lastIndexOf('=');
                if (eq <= 0) continue;
                String nm = line.substring(0, eq).replace("*", "").trim();
                String g = line.substring(eq + 1).trim().toUpperCase();
                if (g.startsWith("F")) gender.put(nm, "F");
                else if (g.startsWith("M")) gender.put(nm, "M");
            }
        }
        String narr = prefs.getString("g_voice", GeminiTts.DEFAULT_VOICE);
        int mi = 0, fi = 0;
        boolean nextMale = true;
        JSONObject cfg = new JSONObject();
        JSONObject cs = new JSONObject();
        JSONArray na = new JSONArray();
        for (String n : keep) {
            na.put(n);
            String g = gender.get(n);
            if (g == null) {
                g = nextMale ? "M" : "F";
                nextMale = !nextMale;
            }
            String v;
            do {
                if (g.equals("F")) v = FEMALE_POOL[fi++ % FEMALE_POOL.length];
                else v = MALE_POOL[mi++ % MALE_POOL.length];
            } while (v.equals(narr) && (mi + fi) < 80);
            cs.put(n, new JSONObject().put("v", v).put("s", ""));
        }
        cfg.put("on", true);
        cfg.put("names", na);
        cfg.put("c", cs);
        cfg.put("narr", new JSONObject().put("v", "").put("s", ""));
        return cfg;
    }
}
