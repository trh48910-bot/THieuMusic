package com.monoplay.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Discord only renders images it can fetch over HTTPS, so covers are uploaded to a public
 * temporary host unless sharing is switched off for that picture. Hosts are tried in order,
 * so one that is blocked by DNS or returning errors does not stop the cover from showing.
 */
final class DiscordCover {
    private static final class Host {
        final String name, endpoint, field, resultRegex;
        final long reuseMs;
        final String[] extra;

        Host(String name, String endpoint, String field, String resultRegex, long reuseMs,
             String... extra) {
            this.name = name;
            this.endpoint = endpoint;
            this.field = field;
            this.resultRegex = resultRegex;
            this.reuseMs = reuseMs;
            this.extra = extra;
        }
    }

    private static final long HOUR_MS = 60L * 60 * 1000;
    private static final Host[] HOSTS = {
            new Host("x0.at", "https://x0.at/", "file",
                    "https://x0\\.at/\\S+", 48 * HOUR_MS),
            new Host("uguu", "https://uguu.se/upload?output=text", "files[]",
                    "https://([a-z0-9-]+\\.)?uguu\\.se/\\S+", 150 * HOUR_MS / 60),
            new Host("litterbox", "https://litterbox.catbox.moe/resources/internals/api.php",
                    "fileToUpload", "https://litter\\.catbox\\.moe/\\S+", 23 * HOUR_MS,
                    "reqtype", "fileupload", "time", "24h"),
    };
    private static final long RETRY_MS = 60_000L;

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> FAILED_AT = new ConcurrentHashMap<>();
    private static volatile String status = "chưa tải ảnh nào";

    private DiscordCover() {}

    static String status() {
        return status;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences("discord_cover_share", Context.MODE_PRIVATE);
    }

    static boolean isShared(Context context, String coverFile) {
        return prefs(context).getBoolean("share:" + coverFile, true);
    }

    /** Keyed by cover file, so every new picture is shared until switched off. */
    static void setShared(Context context, String coverFile, boolean shared) {
        prefs(context).edit().putBoolean("share:" + coverFile, shared).apply();
        FAILED_AT.remove(coverFile);
    }

    /** Returns the link, or "" when private, pending or failed. */
    static String urlFor(Context context, String coverFile) {
        if (coverFile == null || coverFile.isEmpty() || !isShared(context, coverFile)) return "";
        Context app = context.getApplicationContext();
        SharedPreferences prefs = prefs(app);
        String cached = prefs.getString("link:" + coverFile, "");
        long left = prefs.getLong("until:" + coverFile, 0L) - System.currentTimeMillis();
        if (!cached.isEmpty() && left > 0) return cached;

        Long failed = FAILED_AT.get(coverFile);
        if (failed != null && SystemClock.elapsedRealtime() - failed < RETRY_MS) return "";
        if (!IN_FLIGHT.add(coverFile)) return "";

        status = "đang tải ảnh lên";
        POOL.execute(() -> {
            try {
                File file = new File(new File(app.getFilesDir(), "covers"), coverFile);
                StringBuilder errors = new StringBuilder();
                java.util.List<Host> hosts = new java.util.ArrayList<>();
                String key = app.getString(R.string.imgbb_key).trim();
                if (!key.isEmpty()) {
                    hosts.add(new Host("imgbb", "https://api.imgbb.com/1/upload", "image",
                            "https://i\\.ibb\\.co/\\S+", 23 * HOUR_MS,
                            "key", key, "expiration", "86400"));
                }
                java.util.Collections.addAll(hosts, HOSTS);
                for (Host host : hosts) {
                    try {
                        String url = upload(host, file);
                        prefs.edit()
                                .putString("link:" + coverFile, url)
                                .putLong("until:" + coverFile,
                                        System.currentTimeMillis() + host.reuseMs)
                                .apply();
                        FAILED_AT.remove(coverFile);
                        status = url;
                        return;
                    } catch (Exception e) {
                        errors.append("\n").append(host.name).append(": ").append(e.getMessage());
                    }
                }
                FAILED_AT.put(coverFile, SystemClock.elapsedRealtime());
                status = "lỗi tải ảnh:" + errors;
            } finally {
                IN_FLIGHT.remove(coverFile);
            }
        });
        return "";
    }

    private static String upload(Host host, File file) throws IOException {
        String boundary = "----HieuMusic" + System.nanoTime();
        StringBuilder form = new StringBuilder();
        for (int i = 0; i < host.extra.length; i += 2) {
            form.append("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"").append(host.extra[i])
                    .append("\"\r\n\r\n").append(host.extra[i + 1]).append("\r\n");
        }
        form.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"").append(host.field)
                .append("\"; filename=\"cover.jpg\"\r\n")
                .append("Content-Type: image/jpeg\r\n\r\n");
        byte[] head = form.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);

        HttpURLConnection conn = (HttpURLConnection) new URL(host.endpoint).openConnection();
        try (InputStream in = new FileInputStream(file)) {
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("User-Agent", "HieuMusic/1.3");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(head);
                copy(in, out);
                out.write(tail);
            }
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream response = conn.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                copy(response, body);
                String url = new String(body.toByteArray(), StandardCharsets.UTF_8).trim();
                if (host.name.equals("imgbb")) {
                    try {
                        url = new org.json.JSONObject(url).getJSONObject("data").getString("url");
                    } catch (org.json.JSONException e) {
                        throw new IOException("phản hồi không hợp lệ");
                    }
                }
                if (!url.matches(host.resultRegex) || url.length() > 256) {
                    throw new IOException("phản hồi không hợp lệ");
                }
                return url;
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
}
