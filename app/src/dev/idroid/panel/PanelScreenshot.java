// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Captures the running guest's native-resolution framebuffer (from DisplayLink's AHardwareBuffer
 * under GPU rendering, or PanelView's CPU bitmap fallback) and saves it as a lossless PNG to
 * Android's Pictures/iDroid folder via MediaStore.
 */
final class PanelScreenshot {
    private static final String CHANNEL = "screenshots";
    private static final int NOTIFICATION_ID = 42;

    private PanelScreenshot() { }

    static void captureAndSave(Context context) {
        Context app = context.getApplicationContext();
        Bitmap bmp = captureNativeBitmap();
        if (bmp == null) {
            toast(app, app.getString(R.string.screenshot_no_frame));
            return;
        }
        int width = bmp.getWidth();
        int height = bmp.getHeight();
        try {
            Uri uri = saveToMediaStore(app, bmp);
            if (uri == null) {
                toast(app, app.getString(R.string.screenshot_failed));
                return;
            }
            toast(app, app.getString(R.string.screenshot_saved, width, height));
            postSavedNotification(app, uri, bmp, width, height);
        } catch (IOException | RuntimeException e) {
            Log.w("iDroid", "screenshot save failed", e);
            toast(app, app.getString(R.string.screenshot_failed));
        } finally {
            bmp.recycle();
        }
    }

    private static Bitmap captureNativeBitmap() {
        if (Build.VERSION.SDK_INT >= 29) {
            int[] meta = new int[3];
            HardwareBuffer hb = DisplayLink.captureNative(meta);
            if (hb != null) {
                Bitmap hw = null;
                Bitmap sw = null;
                try {
                    hw = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB));
                    if (hw != null) {
                        sw = hw.copy(Bitmap.Config.ARGB_8888, false);
                    }
                } catch (RuntimeException e) {
                    Log.w("iDroid", "HardwareBuffer screenshot wrap/copy failed", e);
                } finally {
                    if (hw != null) hw.recycle();
                    hb.close();
                }
                if (sw != null) {
                    return cropAndOrient(sw, meta[0], meta[1], meta[2]);
                }
            }
        }
        return PanelView.captureCpuFrame();
    }

    private static Bitmap cropAndOrient(Bitmap src, int width, int height, int quarterTurns) {
        int w = width > 0 && width <= src.getWidth() ? width : src.getWidth();
        int h = height > 0 && height <= src.getHeight() ? height : src.getHeight();
        int q = quarterTurns & 3;
        if (w == src.getWidth() && h == src.getHeight() && q == 0) {
            return src;
        }
        Matrix m = null;
        if (q != 0) {
            m = new Matrix();
            m.postRotate(q == 1 ? 270f : (q == 2 ? 180f : 90f));
        }
        Bitmap out = Bitmap.createBitmap(src, 0, 0, w, h, m, false);
        if (out != src) src.recycle();
        return out;
    }

    private static Uri saveToMediaStore(Context app, Bitmap bmp) throws IOException {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String filename = "iDroid_" + stamp + ".png";
        ContentResolver cr = app.getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
        cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        cv.put(MediaStore.Images.Media.WIDTH, bmp.getWidth());
        cv.put(MediaStore.Images.Media.HEIGHT, bmp.getHeight());
        if (Build.VERSION.SDK_INT >= 29) {
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/iDroid");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);
        }
        Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) return null;
        boolean ok = false;
        try {
            try (OutputStream out = cr.openOutputStream(uri)) {
                if (out == null) throw new IOException("openOutputStream returned null");
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw new IOException("PNG compress failed");
                }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                cr.update(uri, done, null, null);
            }
            ok = true;
            return uri;
        } finally {
            if (!ok) {
                try {
                    cr.delete(uri, null, null);
                } catch (RuntimeException ignored) { }
            }
        }
    }

    private static void postSavedNotification(Context app, Uri uri, Bitmap bmp, int width, int height) {
        if (Build.VERSION.SDK_INT >= 33
                && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, app.getString(R.string.screenshot_channel),
                NotificationManager.IMPORTANCE_DEFAULT));

        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "image/png")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent open = PendingIntent.getActivity(app, NOTIFICATION_ID, view,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        // Downscale preview copy for Notification binder size safety.
        Bitmap preview = makePreview(bmp, 720);
        try {
            Notification.Builder nb = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_launcher_monochrome)
                    .setContentTitle(app.getString(R.string.screenshot_saved_title))
                    .setContentText(app.getString(R.string.screenshot_saved_body, width, height))
                    .setContentIntent(open)
                    .setAutoCancel(true);
            if (preview != null) {
                nb.setLargeIcon(preview)
                        .setStyle(new Notification.BigPictureStyle().bigPicture(preview));
            }
            nm.notify(NOTIFICATION_ID, nb.build());
        } finally {
            if (preview != null && preview != bmp) preview.recycle();
        }
    }

    private static Bitmap makePreview(Bitmap src, int maxEdge) {
        int w = src.getWidth();
        int h = src.getHeight();
        int edge = Math.max(w, h);
        if (edge <= maxEdge) return src.copy(Bitmap.Config.ARGB_8888, false);
        float scale = (float) maxEdge / (float) edge;
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * scale)),
                Math.max(1, Math.round(h * scale)), true);
    }

    private static void toast(Context app, String text) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(app, text, Toast.LENGTH_SHORT).show());
    }
}
