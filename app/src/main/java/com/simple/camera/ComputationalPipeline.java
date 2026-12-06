package com.simple.camera;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.Image;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * High-resolution computational photography pipeline:
 * 1. Lucky Imaging: picks sharpest frame via Laplacian variance as reference anchor
 * 2. Coarse-to-Fine 1px handheld patch alignment (HDR+ / RawLens style)
 * 3. Ghost-rejected exposure fusion (Mertens / Open Camera)
 * 4. Shadow Chroma Denoise + Edge-Preserving Bilateral Shadow Luma Denoise
 * 5. Gentle Tint-Clean Auto White Balance
 * 6. Open Camera DRO local luminance grid (with CLAHE-style clamping) + AgX roll-off
 * 7. Integral-Image Multi-Scale Clarity + Thresholded Fine Crispness
 */
public final class ComputationalPipeline {

    private static final int[] WEIGHT_LUT = new int[256];
    private static final int[] AGX_TONE_LUT = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            float x = i / 255f;
            float d = x - 0.50f;
            WEIGHT_LUT[i] = Math.max(4, Math.round((float) Math.exp(-10.0f * d * d) * 256f));

            float lifted = (float) Math.pow(x, 0.93);
            float s = lifted * lifted * (3f - 2f * lifted);
            float out = 0.70f * lifted + 0.30f * s;
            AGX_TONE_LUT[i] = clamp(Math.round(out * 255f));
        }
    }

    private ComputationalPipeline() {}

    public static int[] yuv420ToArgb(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();
        int[] out = new int[width * height];

        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();

        int yRowStride = planes[0].getRowStride();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();

        for (int y = 0; y < height; y++) {
            int yRowOffset = y * yRowStride;
            int uvRowOffset = (y >> 1) * uvRowStride;
            for (int x = 0; x < width; x++) {
                int yVal = yBuf.get(yRowOffset + x) & 0xFF;
                int uvIdx = uvRowOffset + (x >> 1) * uvPixelStride;
                int uVal = (uBuf.get(uvIdx) & 0xFF) - 128;
                int vVal = (vBuf.get(uvIdx) & 0xFF) - 128;

                int r = (int) (yVal + 1.402f * vVal);
                int g = (int) (yVal - 0.344136f * uVal - 0.714136f * vVal);
                int b = (int) (yVal + 1.772f * uVal);

                out[y * width + x] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
            }
        }
        return out;
    }

    public static Bitmap processBurstToBitmap(List<int[]> frames, int width, int height,
                                              int rotationDeg, boolean mirror) {
        int n = frames.size();
        if (n == 0) return null;

        // 1. Lucky Imaging: pick the sharpest frame as reference anchor
        int refIdx = pickSharpestFrame(frames, width, height);
        int[] base = frames.get(refIdx);
        int len = width * height;

        // 2. Coarse-to-Fine 1px alignment to sharpest anchor
        int[] dx = new int[n];
        int[] dy = new int[n];
        for (int k = 0; k < n; k++) {
            if (k != refIdx) {
                int[] shift = estimateShiftCoarseToFine(base, frames.get(k), width, height);
                dx[k] = shift[0];
                dy[k] = shift[1];
            }
        }

        // 3. Ghost-rejected exposure fusion
        int[] fused = new int[len];
        if (n == 1) {
            System.arraycopy(base, 0, fused, 0, len);
        } else {
            for (int y = 0; y < height; y++) {
                int row = y * width;
                for (int x = 0; x < width; x++) {
                    int idx = row + x;
                    int bp = base[idx];
                    int br = (bp >> 16) & 0xFF;
                    int bg = (bp >> 8) & 0xFF;
                    int bb = bp & 0xFF;
                    int baseLum = (77 * br + 150 * bg + 29 * bb) >> 8;

                    int rAcc = 0, gAcc = 0, bAcc = 0, wSum = 0;
                    for (int k = 0; k < n; k++) {
                        int sx = x + dx[k];
                        int sy = y + dy[k];
                        if (sx < 0 || sx >= width || sy < 0 || sy >= height) continue;
                        int p = frames.get(k)[sy * width + sx];
                        int r = (p >> 16) & 0xFF;
                        int g = (p >> 8) & 0xFF;
                        int b = p & 0xFF;
                        int lum = (77 * r + 150 * g + 29 * b) >> 8;

                        int w = WEIGHT_LUT[lum];
                        if (k != refIdx && Math.abs(lum - baseLum) > 50) {
                            w >>= 3;
                        }
                        rAcc += r * w;
                        gAcc += g * w;
                        bAcc += b * w;
                        wSum += w;
                    }
                    if (wSum == 0) {
                        fused[idx] = bp;
                    } else {
                        fused[idx] = 0xFF000000
                                | ((rAcc / wSum) << 16)
                                | ((gAcc / wSum) << 8)
                                | (bAcc / wSum);
                    }
                }
            }
        }

        // 4. Shadow Chroma Denoise + Edge-Preserving Bilateral Shadow Luma Denoise
        denoiseShadows(fused, width, height);

        // 5. Gentle 12% Gray-World tint cleanup
        float[] wbGains = computeSubtleWbGains(fused, width, height);

        // 6. Local DRO grid (CLAHE-clamped) + AgX Highlight Roll-off + Skin-Safe Vibrance
        final int gw = 32;
        final int gh = 24;
        float[] localGrid = buildLocalLuminanceGrid(fused, width, height, gw, gh);
        int[] lumaPlane = new int[len];

        for (int y = 0; y < height; y++) {
            float gy = ((float) y / height) * (gh - 1);
            int y0 = Math.min(gh - 1, (int) gy);
            int y1 = Math.min(gh - 1, y0 + 1);
            float fy = gy - y0;
            int row = y * width;

            for (int x = 0; x < width; x++) {
                float gx = ((float) x / width) * (gw - 1);
                int x0 = Math.min(gw - 1, (int) gx);
                int x1 = Math.min(gw - 1, x0 + 1);
                float fx = gx - x0;

                float l00 = localGrid[y0 * gw + x0];
                float l10 = localGrid[y0 * gw + x1];
                float l01 = localGrid[y1 * gw + x0];
                float l11 = localGrid[y1 * gw + x1];
                float localLum = (l00 * (1 - fx) + l10 * fx) * (1 - fy)
                        + (l01 * (1 - fx) + l11 * fx) * fy;

                int idx = row + x;
                int p = fused[idx];
                int r = clamp(Math.round(((p >> 16) & 0xFF) * wbGains[0]));
                int g = clamp(Math.round(((p >> 8) & 0xFF) * wbGains[1]));
                int b = clamp(Math.round((p & 0xFF) * wbGains[2]));
                int lum = (77 * r + 150 * g + 29 * b) >> 8;

                if (lum > 0) {
                    // Contrast-limited local DRO lift (capped at 1.15x so shadows stay natural, not washed out)
                    float droBoost = Math.min(1.15f, 1f + 0.28f * Math.max(0f, 0.45f - localLum));
                    int targetLum = AGX_TONE_LUT[lum];
                    float scale = ((float) targetLum / lum) * droBoost;
                    r = clamp(Math.round(r * scale));
                    g = clamp(Math.round(g * scale));
                    b = clamp(Math.round(b * scale));
                }

                int maxC = Math.max(r, Math.max(g, b));
                int minC = Math.min(r, Math.min(g, b));
                int avg = (r + g + b) / 3;
                if (avg > 205) {
                    float desat = ((avg - 205) / 50f) * 0.25f;
                    r = clamp(Math.round(r + (avg - r) * desat));
                    g = clamp(Math.round(g + (avg - g) * desat));
                    b = clamp(Math.round(b + (avg - b) * desat));
                } else {
                    int sat = maxC - minC;
                    float vib = 0.16f * (1f - (sat / 255f));
                    r = clamp(Math.round(r + (r - avg) * vib));
                    g = clamp(Math.round(g + (g - avg) * vib));
                    b = clamp(Math.round(b + (b - avg) * vib));
                }

                lumaPlane[idx] = (77 * r + 150 * g + 29 * b) >> 8;
                fused[idx] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }

        // 7. Integral-Image Multi-Scale Clarity + Thresholded Fine Crispness
        applyIntegralClarity(fused, lumaPlane, width, height, 10, 0.16f);

        int[] out = new int[len];
        System.arraycopy(fused, 0, out, 0, len);
        for (int y = 1; y < height - 1; y++) {
            int row = y * width;
            for (int x = 1; x < width - 1; x++) {
                int idx = row + x;
                int c = fused[idx];
                int cr = (c >> 16) & 0xFF;
                int cg = (c >> 8) & 0xFF;
                int cb = c & 0xFF;

                int up = fused[idx - width];
                int dn = fused[idx + width];
                int lf = fused[idx - 1];
                int rt = fused[idx + 1];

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

        Bitmap bmp = Bitmap.createBitmap(out, width, height, Bitmap.Config.ARGB_8888);
        if (rotationDeg == 0 && !mirror) return bmp;
        Matrix m = new Matrix();
        if (mirror) m.postScale(-1f, 1f, width / 2f, height / 2f);
        if (rotationDeg != 0) m.postRotate(rotationDeg);
        Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, width, height, m, true);
        if (rotated != bmp) bmp.recycle();
        return rotated;
    }

    private static int pickSharpestFrame(List<int[]> frames, int w, int h) {
        if (frames.size() <= 1) return 0;
        int bestIdx = frames.size() / 2;
        long bestScore = -1;
        int startX = w / 4, endX = (w * 3) / 4;
        int startY = h / 4, endY = (h * 3) / 4;

        for (int k = 0; k < frames.size(); k++) {
            int[] f = frames.get(k);
            long lapSum = 0;
            for (int y = startY + 1; y < endY - 1; y += 6) {
                int row = y * w;
                for (int x = startX + 1; x < endX - 1; x += 6) {
                    int c = (f[row + x] >> 8) & 0xFF;
                    int up = (f[row - w + x] >> 8) & 0xFF;
                    int dn = (f[row + w + x] >> 8) & 0xFF;
                    int lf = (f[row + x - 1] >> 8) & 0xFF;
                    int rt = (f[row + x + 1] >> 8) & 0xFF;
                    int lap = Math.abs(4 * c - up - dn - lf - rt);
                    lapSum += (long) lap * lap;
                }
            }
            if (lapSum > bestScore) {
                bestScore = lapSum;
                bestIdx = k;
            }
        }
        return bestIdx;
    }

    private static int[] estimateShiftCoarseToFine(int[] base, int[] target, int w, int h) {
        int startX = w / 4, endX = (w * 3) / 4;
        int startY = h / 4, endY = (h * 3) / 4;

        // Coarse pass: step 4 over [-16..16]
        int coarseDx = 0, coarseDy = 0;
        long bestSad = Long.MAX_VALUE;
        for (int dy = -16; dy <= 16; dy += 4) {
            for (int dx = -16; dx <= 16; dx += 4) {
                long sad = computeSad(base, target, w, h, startX, endX, startY, endY, dx, dy, 12);
                if (sad < bestSad) {
                    bestSad = sad;
                    coarseDx = dx;
                    coarseDy = dy;
                }
            }
        }

        // Fine 1px pass over [-3..3] around coarse minimum
        int bestDx = coarseDx, bestDy = coarseDy;
        bestSad = Long.MAX_VALUE;
        for (int dy = coarseDy - 3; dy <= coarseDy + 3; dy++) {
            for (int dx = coarseDx - 3; dx <= coarseDx + 3; dx++) {
                long sad = computeSad(base, target, w, h, startX, endX, startY, endY, dx, dy, 8);
                if (sad < bestSad) {
                    bestSad = sad;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
        return new int[]{bestDx, bestDy};
    }

    private static long computeSad(int[] base, int[] target, int w, int h,
                                   int startX, int endX, int startY, int endY,
                                   int dx, int dy, int step) {
        long sad = 0;
        for (int y = startY; y < endY; y += step) {
            int sy = y + dy;
            if (sy < 0 || sy >= h) continue;
            int baseRow = y * w;
            int tgtRow = sy * w;
            for (int x = startX; x < endX; x += step) {
                int sx = x + dx;
                if (sx < 0 || sx >= w) continue;
                int bLum = (base[baseRow + x] >> 8) & 0xFF;
                int tLum = (target[tgtRow + sx] >> 8) & 0xFF;
                sad += Math.abs(bLum - tLum);
            }
        }
        return sad;
    }

    private static void denoiseShadows(int[] pixels, int w, int h) {
        for (int y = 1; y < h - 1; y++) {
            int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                int idx = row + x;
                int p = pixels[idx];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                int lum = (77 * r + 150 * g + 29 * b) >> 8;
                if (lum >= 65) continue;

                int[] nbrs = {pixels[idx - 1], pixels[idx + 1], pixels[idx - w], pixels[idx + w]};
                int avgR = r, avgG = g, avgB = b;
                int bilatLum = lum * 2;
                int bilatW = 2;

                for (int np : nbrs) {
                    int nr = (np >> 16) & 0xFF;
                    int ng = (np >> 8) & 0xFF;
                    int nb = np & 0xFF;
                    avgR += nr;
                    avgG += ng;
                    avgB += nb;

                    if (lum < 40) {
                        int nLum = (77 * nr + 150 * ng + 29 * nb) >> 8;
                        if (Math.abs(nLum - lum) <= 18) {
                            bilatLum += nLum;
                            bilatW++;
                        }
                    }
                }
                avgR /= 5;
                avgG /= 5;
                avgB /= 5;
                int avgLum = (77 * avgR + 150 * avgG + 29 * avgB) >> 8;
                int targetLum = (lum < 40) ? (bilatLum / bilatW) : lum;
                int dLum = targetLum - avgLum;
                pixels[idx] = 0xFF000000 | (clamp(avgR + dLum) << 16) | (clamp(avgG + dLum) << 8) | clamp(avgB + dLum);
            }
        }
    }

    private static float[] computeSubtleWbGains(int[] pixels, int w, int h) {
        long rSum = 0, gSum = 0, bSum = 0;
        int count = 0;
        for (int y = 0; y < h; y += 8) {
            int row = y * w;
            for (int x = 0; x < w; x += 8) {
                int p = pixels[row + x];
                rSum += (p >> 16) & 0xFF;
                gSum += (p >> 8) & 0xFF;
                bSum += p & 0xFF;
                count++;
            }
        }
        if (count == 0 || rSum == 0 || gSum == 0 || bSum == 0) return new float[]{1f, 1f, 1f};
        double avg = (rSum + gSum + bSum) / 3.0;
        float gr = (float) (0.88 + 0.12 * (avg / rSum));
        float gg = (float) (0.88 + 0.12 * (avg / gSum));
        float gb = (float) (0.88 + 0.12 * (avg / bSum));
        return new float[]{gr, gg, gb};
    }

    private static void applyIntegralClarity(int[] pixels, int[] luma, int w, int h, int radius, float strength) {
        long[] sat = new long[w * h];
        for (int y = 0; y < h; y++) {
            long rowSum = 0;
            int row = y * w;
            for (int x = 0; x < w; x++) {
                rowSum += luma[row + x];
                sat[row + x] = rowSum + (y > 0 ? sat[(y - 1) * w + x] : 0);
            }
        }

        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - radius - 1);
            int y1 = Math.min(h - 1, y + radius);
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - radius - 1);
                int x1 = Math.min(w - 1, x + radius);

                long sum = sat[y1 * w + x1]
                        - (x0 > 0 ? sat[y1 * w + x0] : 0)
                        - (y0 > 0 ? sat[y0 * w + x1] : 0)
                        + (x0 > 0 && y0 > 0 ? sat[y0 * w + x0] : 0);
                int area = (x1 - x0) * (y1 - y0);
                if (area <= 0) continue;

                int idx = row + x;
                int localMean = (int) (sum / area);
                int diff = luma[idx] - localMean;
                int delta = Math.round(diff * strength);
                if (delta == 0) continue;

                int p = pixels[idx];
                int r = clamp(((p >> 16) & 0xFF) + delta);
                int g = clamp(((p >> 8) & 0xFF) + delta);
                int b = clamp((p & 0xFF) + delta);
                pixels[idx] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    private static float[] buildLocalLuminanceGrid(int[] pixels, int w, int h, int gw, int gh) {
        float[] grid = new float[gw * gh];
        int cellW = Math.max(1, w / gw);
        int cellH = Math.max(1, h / gh);

        for (int gy = 0; gy < gh; gy++) {
            int yStart = gy * cellH;
            int yEnd = Math.min(h, yStart + cellH);
            for (int gx = 0; gx < gw; gx++) {
                int xStart = gx * cellW;
                int xEnd = Math.min(w, xStart + cellW);
                long sum = 0;
                int count = 0;
                for (int y = yStart; y < yEnd; y += 4) {
                    int row = y * w;
                    for (int x = xStart; x < xEnd; x += 4) {
                        int p = pixels[row + x];
                        int r = (p >> 16) & 0xFF;
                        int g = (p >> 8) & 0xFF;
                        int b = p & 0xFF;
                        sum += (77 * r + 150 * g + 29 * b) >> 8;
                        count++;
                    }
                }
                grid[gy * gw + gx] = count > 0 ? (sum / (255f * count)) : 0.5f;
            }
        }
        return grid;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
