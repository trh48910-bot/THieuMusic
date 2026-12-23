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
 * Discord only renders images it can fetch over HTTPS. Covers stay on the device unless
 * sharing is switched on for that picture; a shared one goes to Litterbox, whose public
 * link expires after 24 hours.
 */
final class DiscordCover {
    private static final String ENDPOINT =
            "https://litterbox.catbox.moe/resources/internals/api.php";
    private static final String RESULT_PREFIX = "https://litter.catbox.moe/";
    private static final long REUPLOAD_AFTER_MS = 23L * 60 * 60 * 1000;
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
        return prefs(context).getBoolean("share:" + coverFile, false);
    }

    /** Keyed by cover file, so every new picture starts private again. */
    static void setShared(Context context, String coverFile, boolean shared) {
        prefs(context).edit().putBoolean("share:" + coverFile, shared).apply();
        FAILED_AT.remove(coverFile);
    }

    /** Returns the link, or "" when private, pending or failed. */
    static String urlFor(Context context, String coverFile) {
        if (coverFile == null || coverFile.isEmpty() || !isShared(context, coverFile)) return "";
        Context app = context.getApplicationContext();
        SharedPreferences prefs = prefs(app);
        String cached = prefs.getString("url:" + coverFile, "");
        long age = System.currentTimeMillis() - prefs.getLong("at:" + coverFile, 0L);
        if (!cached.isEmpty() && age >= 0 && age < REUPLOAD_AFTER_MS) return cached;

        Long failed = FAILED_AT.get(coverFile);
        if (failed != null && SystemClock.elapsedRealtime() - failed < RETRY_MS) return "";
        if (!IN_FLIGHT.add(coverFile)) return "";

        status = "đang tải ảnh lên";
        POOL.execute(() -> {
            try {
                String url = upload(new File(new File(app.getFilesDir(), "covers"), coverFile));
                prefs.edit()
                        .putString("url:" + coverFile, url)
                        .putLong("at:" + coverFile, System.currentTimeMillis())
                        .apply();
                FAILED_AT.remove(coverFile);
                status = url;
            } catch (Exception e) {
                FAILED_AT.put(coverFile, SystemClock.elapsedRealtime());
                status = "lỗi tải ảnh: " + e.getMessage();
            } finally {
                IN_FLIGHT.remove(coverFile);
            }
        });
        return "";
    }

    private static String upload(File file) throws IOException {
        String boundary = "----HieuMusic" + System.nanoTime();
        byte[] head = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"reqtype\"\r\n\r\nfileupload\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"time\"\r\n\r\n24h\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"fileToUpload\"; filename=\"cover.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);

        HttpURLConnection conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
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
                if (!url.startsWith(RESULT_PREFIX) || url.length() > 256) {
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
