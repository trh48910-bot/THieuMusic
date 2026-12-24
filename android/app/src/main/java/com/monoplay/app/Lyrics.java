package com.monoplay.app;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Timed lyrics: an .lrc file per track, added by hand or fetched once from LRCLIB. */
final class Lyrics {
    private static final Pattern STAMP = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]");
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Set<String> SEARCHED = ConcurrentHashMap.newKeySet();

    private static volatile String loadedId = "";
    private static volatile TreeMap<Long, String> lines = new TreeMap<>();

    private Lyrics() {}

    private static File file(Context c, String trackId) {
        return new File(new File(c.getFilesDir(), "lyrics"), trackId + ".lrc");
    }

    private static final String PREFS = "lyrics";
    private static final int DEFAULT_LEAD_MS = 3000;

    static int leadMs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("lead", DEFAULT_LEAD_MS);
    }

    static void setLeadMs(Context c, int ms) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("lead", ms).apply();
    }

    static String lineAt(Context c, String trackId, String title, long durationMs, long posMs) {
        if (trackId.isEmpty()) return "";
        if (!trackId.equals(loadedId)) load(c.getApplicationContext(), trackId, title, durationMs);
        Map.Entry<Long, String> e = lines.floorEntry(posMs);
        return e == null ? "" : e.getValue();
    }

    private static void load(Context c, String id, String title, long durationMs) {
        loadedId = id;
        lines = new TreeMap<>();
        IO.execute(() -> {
            try {
                File f = file(c, id);
                if (!f.exists()) {
                    if (!SEARCHED.add(id)) return;
                    String found = search(title, durationMs);
                    if (found == null || f.exists()) return;
                    write(f, found);
                }
                TreeMap<Long, String> parsed;
                try (InputStream in = new FileInputStream(f)) {
                    parsed = parse(read(in));
                }
                if (id.equals(loadedId)) lines = group(parsed);
            } catch (Exception ignored) {
                SEARCHED.remove(id);
            }
        });
    }

    /** Saves a user supplied .lrc. Returns false if it holds no timestamps. */
    static boolean importFile(Context c, String trackId, Uri uri) {
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) return false;
            String text = read(in);
            if (parse(text).isEmpty()) return false;
            write(file(c, trackId), text);
            loadedId = "";
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static TreeMap<Long, String> parse(String text) {
        TreeMap<Long, String> out = new TreeMap<>();
        for (String raw : text.split("\n")) {
            Matcher m = STAMP.matcher(raw);
            java.util.List<Long> times = new java.util.ArrayList<>();
            int end = 0;
            while (m.find() && m.start() == end) {
                String frac = m.group(3) == null ? "0" : (m.group(3) + "00").substring(0, 3);
                times.add(Long.parseLong(m.group(1)) * 60000
                        + Long.parseLong(m.group(2)) * 1000 + Long.parseLong(frac));
                end = m.end();
            }
            String words = raw.substring(end).trim();
            for (Long t : times) out.put(t, words);
        }
        return out;
    }

    /** Joins short, rapid lines so fast verses need fewer updates and do not fall behind. */
    private static TreeMap<Long, String> group(TreeMap<Long, String> in) {
        TreeMap<Long, String> out = new TreeMap<>();
        long start = 0;
        String text = "";
        for (Map.Entry<Long, String> e : in.entrySet()) {
            String next = e.getValue();
            boolean join = !text.isEmpty() && !next.isEmpty() && e.getKey() - start < 5000
                    && text.length() + next.length() + 3 <= 72;
            if (join) {
                text = text + " / " + next;
            } else {
                start = e.getKey();
                text = next;
            }
            out.put(start, text);
        }
        return out;
    }

    private static String search(String title, long durationMs) throws Exception {
        String q = title.replaceAll("(?i)[\\[(][^\\])]*[\\])]", " ")
                .replaceAll("(?i)official|music video|\\bmv\\b|lyrics?( video)?|audio|\\|", " ")
                .replaceAll("[_\\-]+", " ").replaceAll("\\s+", " ").trim();
        if (q.isEmpty()) return null;
        HttpURLConnection conn = (HttpURLConnection)
                new URL("https://lrclib.net/api/search?q=" + Uri.encode(q)).openConnection();
        try {
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(20_000);
            conn.setRequestProperty("User-Agent", "HieuMusic/1.4 (Android)");
            if (conn.getResponseCode() != 200) throw new IOException("HTTP");
            JSONArray hits;
            try (InputStream in = conn.getInputStream()) {
                hits = new JSONArray(read(in));
            }
            String best = null;
            double bestDiff = 4.0; // seconds; a different cut would be out of sync
            for (int i = 0; i < hits.length(); i++) {
                JSONObject o = hits.getJSONObject(i);
                if (o.isNull("syncedLyrics")) continue;
                double diff = Math.abs(o.optDouble("duration", 0) - durationMs / 1000.0);
                if (diff <= bestDiff) {
                    bestDiff = diff;
                    best = o.getString("syncedLyrics");
                }
            }
            return best;
        } finally {
            conn.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (out.size() > 2_000_000) throw new IOException("file quá lớn");
        }
        String s = new String(out.toByteArray(), StandardCharsets.UTF_8);
        return s.startsWith("\uFEFF") ? s.substring(1) : s;
    }

    private static void write(File f, String text) throws IOException {
        File dir = f.getParentFile();
        if (dir != null) dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
