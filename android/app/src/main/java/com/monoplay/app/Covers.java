package com.monoplay.app;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Per-track cover art. Files live in filesDir/covers and are owned by the Rust store. */
final class Covers {
    private static final int STORE_PX = 512;

    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(4 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount() / 1024;
        }
    };

    private Covers() {}

    /** Returns null when the track has no cover or the file cannot be decoded. */
    static Bitmap load(Context ctx, String coverFile, int maxPx) {
        if (coverFile == null || coverFile.isEmpty()) return null;
        String key = coverFile + "@" + maxPx;
        Bitmap cached = CACHE.get(key);
        if (cached != null) return cached;

        String path = new File(new File(ctx.getFilesDir(), "covers"), coverFile).getPath();
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, bounds);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxPx);
        Bitmap bmp = BitmapFactory.decodeFile(path, opts);
        if (bmp != null) CACHE.put(key, bmp);
        return bmp;
    }

    /** Decodes a picked image, center-crops it square and writes a temporary JPEG. */
    static File importToTemp(Context ctx, Uri uri) throws IOException {
        Bitmap src = decode(ctx.getContentResolver(), uri);
        if (src == null) throw new IOException("Không đọc được ảnh");
        int side = Math.min(src.getWidth(), src.getHeight());
        Bitmap square = Bitmap.createBitmap(src,
                (src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
        if (side > STORE_PX) square = Bitmap.createScaledBitmap(square, STORE_PX, STORE_PX, true);

        // JPEG has no alpha: put transparent PNG/WebP on white instead of black.
        Bitmap flat = Bitmap.createBitmap(square.getWidth(), square.getHeight(), Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(flat);
        canvas.drawColor(android.graphics.Color.WHITE);
        canvas.drawBitmap(square, 0, 0, null);
        square = flat;

        File tmp = File.createTempFile("cover", ".jpg", ctx.getFilesDir());
        boolean ok = false;
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            ok = square.compress(Bitmap.CompressFormat.JPEG, 90, out);
        } finally {
            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        if (!ok) throw new IOException("Không lưu được ảnh bìa");
        return tmp;
    }

    private static int sampleSize(int width, int height, int targetPx) {
        int sample = 1;
        while (Math.min(width, height) / (sample * 2) >= targetPx) sample *= 2;
        return sample;
    }

    private static Bitmap decode(ContentResolver resolver, Uri uri) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ImageDecoder applies EXIF rotation.
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri),
                    (decoder, info, source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        decoder.setTargetSampleSize(sampleSize(
                                info.getSize().getWidth(), info.getSize().getHeight(), STORE_PX));
                    });
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try (InputStream in = resolver.openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, opts);
        }
        opts.inSampleSize = sampleSize(opts.outWidth, opts.outHeight, STORE_PX);
        opts.inJustDecodeBounds = false;
        try (InputStream in = resolver.openInputStream(uri)) {
            return BitmapFactory.decodeStream(in, null, opts);
        }
    }
}
