<p align="center">
  <img src="assets/logo.png" width="110" alt="PureLens Logo" />
</p>

<h1 align="center">PureLens</h1>

<p align="center">
  <strong>A zero-bloat Android Camera2 app built for clean, natural computational photos and true Bayer RAW (.dng) capture.</strong>
</p>

<p align="center">
  <a href="https://github.com/arjncx-lang/PureLens/releases">Download Optimized Release APK</a>
</p>

---

## Why I Created This

Stock Android OEM camera apps are overloaded with forced beauty smoothing, artificial AI sharpening, ads, watermarks, and sluggish UI — while either hiding `RAW` support completely or locking it behind bloated "Pro" menus.

I built **PureLens** to strip away all the junk and get **everything out of the phone's actual camera hardware**:
- **Real, crisp, natural photos** in `PHOTO` mode using proven open-source computational photography algorithms (no plastic skin smoothing or AI hallucinations).
- **True pre-ISP Bayer `.dng` files** in `RAW` mode on both front and back cameras (when supported by hardware).
- **Instant, clean interface** with zero ads, zero telemetry, and direct integration with [Galleries](https://github.com/arjncx-lang/Galleries).

---

## Screenshot

<p align="center">
  <img src="assets/screenshot.png" width="320" alt="PureLens App Screenshot" />
</p>

---

## How `PHOTO` Mode Works (Computational Pipeline)

Instead of relying on a single noisy frame or aggressive OEM filters, `PHOTO` mode runs a 7-stage native Camera2 pipeline (`ComputationalPipeline.java`):

1. **AF/AE Pre-Capture Lock + OIS/EIS**: Locks focus and exposure before firing (for sharp close-ups and landscapes) with hardware optical/video stabilization and `HIGH_QUALITY` ISP flags.
2. **Locked-AE/AWB 3-Frame `captureBurst()`**: Fires 3 frames back-to-back with locked exposure & white balance to eliminate inter-frame flicker and lag.
3. **Lucky Imaging (`pickSharpestFrame`)**: Scores all 3 frames via Laplacian variance and picks the sharpest frame as the alignment anchor.
4. **Coarse-to-Fine `1px` Alignment + Ghost Rejection**: Aligns frames down to `1px` to eliminate hand-shake blur and suppresses moving-object ghosting.
5. **Shadow Chroma & Bilateral Luma Denoise**: Smooths color speckles and dark shadow grain while preserving edges.
6. **Local DRO + AgX Highlight Roll-off**: `32×24` local luminance grid (contrast-limited) lifts shadows naturally while AgX-style roll-off keeps bright highlights creamy and unclipped.
7. **Integral-Image Multi-Scale Clarity + Thresholded Crispness**: Fast summed-area-table local contrast and edge-only sharpening, saved at `98%` JPEG quality.

---

## Features

- **`PHOTO` & `RAW` Modes**: Switch between enhanced computational JPEGs and pure `RAW_SENSOR` (`.dng`) in one tap.
- **Essential Controls**: Flash (`OFF` / `ON` / `TORCH`), Timer (`OFF` / `3s` / `10s`), `3×3` Grid, Tap-to-Focus & Meter (with auto-reset), Pinch-to-Zoom, and Front/Back Camera Switch.
- **Direct Gallery Integration**: Opens captured photos straight in [Galleries](https://github.com/arjncx-lang/Galleries) (or your system viewer).
- **Tiny R8-Optimized APK**: Built with `minifyEnabled true` and `shrinkResources true` with zero third-party bloat.

---

## Download & Build

- **Prebuilt APK**: Grab the latest `PureLens-v1.0.0-release.apk` from the [Releases](https://github.com/arjncx-lang/PureLens/releases) page.
- **Build from source**:
  ```bash
  ./gradlew assembleRelease
  ```
  Requires Android SDK 35 (`minSdk 29`), Java 17+.
