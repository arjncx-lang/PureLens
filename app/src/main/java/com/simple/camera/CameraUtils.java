package com.simple.camera;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.media.ExifInterface;
import android.media.Image;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Size;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;

public final class CameraUtils {

    private static final int[] TONE_LUT = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            float x = i / 255f;
            // Subtle shadow lift + smooth highlight roll-off + natural contrast
            float lifted = (float) Math.pow(x, 0.92);
            float s = lifted * lifted * (3f - 2f * lifted);
            float out = 0.72f * lifted + 0.28f * s;
            TONE_LUT[i] = clamp((int) (out * 255f + 0.5f));
        }
    }

    private CameraUtils() {}

    public static Size chooseLargestSize(Size[] sizes) {
        return Collections.max(Arrays.asList(sizes),
                Comparator.comparingLong(s -> (long) s.getWidth() * s.getHeight()));
    }

    public static Size chooseBestSizeWithMaxDim(Size[] sizes, Size targetAspect, int maxDim) {
        double targetRatio = (double) targetAspect.getWidth() / targetAspect.getHeight();
        Size best = null;
        double bestDiff = Double.MAX_VALUE;
        long bestArea = 0;

        for (Size s : sizes) {
            if (s.getWidth() > maxDim || s.getHeight() > maxDim) continue;
            double ratio = (double) s.getWidth() / s.getHeight();
            double diff = Math.abs(ratio - targetRatio);
            long area = (long) s.getWidth() * s.getHeight();
            if (best == null || diff < bestDiff - 0.03
                    || (Math.abs(diff - bestDiff) <= 0.03 && area > bestArea)) {
                best = s;
                bestDiff = diff;
                bestArea = area;
            }
        }
        return best != null ? best : sizes[0];
    }

    public static int getJpegOrientation(CameraCharacteristics chars, int lensFacing, int deviceRotationDegrees) {
        Integer sensorObj = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensor = sensorObj != null ? sensorObj : 90;
        if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            return (sensor + deviceRotationDegrees) % 360;
        }
        return (sensor - deviceRotationDegrees + 360) % 360;
    }

    public static int degreesToExifOrientation(int degrees) {
        switch (degrees) {
            case 90: return ExifInterface.ORIENTATION_ROTATE_90;
            case 180: return ExifInterface.ORIENTATION_ROTATE_180;
            case 270: return ExifInterface.ORIENTATION_ROTATE_270;
            default: return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    /**
     * Applies a fast, natural Apple-style finish to a captured JPEG:
     * gentle shadow lift, highlight roll-off, skin-safe vibrance, and crisp micro-detail.
     */
    public static Bitmap enhanceNaturalJpeg(byte[] jpegBytes) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inMutable = true;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length, opts);
        if (bmp == null) return null;

        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int len = w * h;
        int[] pixels = new int[len];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);

        for (int i = 0; i < len; i++) {
            int p = pixels[i];
            int r = (p >> 16) & 0xFF;
            int g = (p >> 8) & 0xFF;
            int b = p & 0xFF;

            int lum = (77 * r + 150 * g + 29 * b) >> 8;
            if (lum > 0) {
                int targetLum = TONE_LUT[lum];
                r = clamp((r * targetLum) / lum);
                g = clamp((g * targetLum) / lum);
                b = clamp((b * targetLum) / lum);
            }

            // Skin-safe smart vibrance
            int maxC = Math.max(r, Math.max(g, b));
            int minC = Math.min(r, Math.min(g, b));
            int sat = maxC - minC;
            float vib = 0.16f * (1f - (sat / 255f));
            int avg = (r + g + b) / 3;
            r = clamp(Math.round(r + (r - avg) * vib));
            g = clamp(Math.round(g + (g - avg) * vib));
            b = clamp(Math.round(b + (b - avg) * vib));

            pixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }

        // Subtle crispness pass (thresholded so smooth areas stay noise-free)
        int[] out = new int[len];
        System.arraycopy(pixels, 0, out, 0, len);
        for (int y = 1; y < h - 1; y++) {
            int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                int idx = row + x;
                int c = pixels[idx];
                int cr = (c >> 16) & 0xFF;
                int cg = (c >> 8) & 0xFF;
                int cb = c & 0xFF;

                int up = pixels[idx - w];
                int dn = pixels[idx + w];
                int lf = pixels[idx - 1];
                int rt = pixels[idx + 1];

                int br = (((up >> 16) & 0xFF) + ((dn >> 16) & 0xFF) + ((lf >> 16) & 0xFF) + ((rt >> 16) & 0xFF)) >> 2;
                int bg = (((up >> 8) & 0xFF) + ((dn >> 8) & 0xFF) + ((lf >> 8) & 0xFF) + ((rt >> 8) & 0xFF)) >> 2;
                int bb = ((up & 0xFF) + (dn & 0xFF) + (lf & 0xFF) + (rt & 0xFF)) >> 2;

                int dr = cr - br;
                int dg = cg - bg;
                int db = cb - bb;
                if (Math.abs(dr) + Math.abs(dg) + Math.abs(db) > 14) {
                    cr = clamp(cr + (dr >> 2));
                    cg = clamp(cg + (dg >> 2));
                    cb = clamp(cb + (db >> 2));
                }
                out[idx] = 0xFF000000 | (cr << 16) | (cg << 8) | cb;
            }
        }

        bmp.setPixels(out, 0, w, 0, 0, w, h);
        return bmp;
    }

    public static int readExifOrientation(byte[] jpegBytes) {
        try (ByteArrayInputStream bis = new ByteArrayInputStream(jpegBytes)) {
            ExifInterface exif = new ExifInterface(bis);
            return exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception e) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    public static Uri saveDng(ContentResolver resolver, CameraCharacteristics chars,
                              TotalCaptureResult result, Image rawImage, int exifOrientation) throws Exception {
        String name = "RAW_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/SimpleCamera");

        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) return null;

        try (DngCreator dng = new DngCreator(chars, result);
             OutputStream os = resolver.openOutputStream(uri)) {
            dng.setOrientation(exifOrientation);
            if (os != null) {
                dng.writeImage(os, rawImage);
            }
            return uri;
        } catch (Exception e) {
            resolver.delete(uri, null, null);
            throw e;
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
