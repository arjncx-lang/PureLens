<p align="center">
  <img src="assets/logo.png" width="110" alt="PureLens Logo" />
</p>

<h1 align="center">PureLens</h1>

<p align="center">
  <strong>No beauty filters. No AI plastic skin. No bloated OEM camera UI.</strong><br/>
  Just crisp computational photos and true Bayer RAW (<code>.dng</code>) straight from your Android camera sensor.
</p>

<p align="center">
  <a href="https://github.com/arjncx-lang/PureLens/releases">Download Optimized APK</a>
</p>

---

## Why This Exists

Stock Android camera apps ruin photos before you even see them: forced skin smoothing, aggressive sharpening halos, slow UI, ads, and hidden RAW controls.

**PureLens** strips everything down to two fast modes (`PHOTO` and `RAW`) and squeezes the most out of Camera2:
- **`PHOTO` mode**: Fires a 3-frame hardware burst (`captureBurst`), aligns it down to `1px`, rejects motion ghosts, cleans shadow noise, and outputs a sharp, natural 98% JPEG.
- **`RAW` mode**: Captures untouched 10-to-14-bit `RAW_SENSOR` (`.dng`) files on both front and back cameras (when supported by hardware).
- **Zero bloat**: No ads, no analytics, no background services.

---

## Screenshot

<p align="center">
  <img src="assets/screenshot.png?v=2" width="320" alt="PureLens Screenshot" />
</p>

---

## What Happens When You Press the Shutter (`PHOTO`)

1. **AF/AE Lock + Stabilization**: Locks focus and exposure (for sharp close-ups and landscapes) with OIS/EIS and `HIGH_QUALITY` ISP flags.
2. **Locked 3-Frame `captureBurst()`**: Locks exposure and white balance across all 3 frames so there is zero flicker or lag.
3. **Lucky Imaging**: Scores each frame by Laplacian variance and picks the sharpest frame as the anchor.
4. **`1px` Alignment + Ghost Rejection**: Coarse-to-fine patch matching removes hand-shake blur while suppressing moving-object ghosts.
5. **Shadow Denoise**: Cleans color speckles and dark shadow grain without blurring edges.
6. **Local DRO + AgX Roll-Off + Clarity**: Contrast-limited `32x24` shadow lift, creamy highlight roll-off, integral-image local contrast, and edge-only crispness.

---

## Controls

- **Modes**: `PHOTO` (computational JPEG) and `RAW` (`.dng`)
- **Top Bar**: Flash (`OFF` / `ON` / `TORCH`), Timer (`OFF` / `3s` / `10s`), `3x3` Grid
- **Gestures**: Tap-to-Focus & Meter (auto-resets after 4s), Pinch-to-Zoom, Front/Back Switch
- **Gallery Shortcut**: Opens your shot directly in [Galleries](https://github.com/arjncx-lang/Galleries)

---

## Download & Build

- **APK**: Grab `PureLens-v1.0.0-release.apk` from [Releases](https://github.com/arjncx-lang/PureLens/releases).
- **Source Build**:
  ```bash
  ./gradlew assembleRelease
  ```
  Requires Android SDK 35 (`minSdk 29`), Java 17+.


---

## FAQ

- **What makes PureLens different from stock Android camera apps?**
  PureLens uses Android Camera2 with a transparent computational photography pipeline: 3-frame burst alignment, ghost-rejected HDR+ fusion, shadow denoise, local DRO tone mapping, AgX highlight roll-off, and true `RAW_SENSOR` `.dng` capture, with zero bloat, ads, or beauty filters.
- **Does PureLens work offline and save `.dng` RAW files?**
  Yes. PureLens works completely offline and captures full-resolution 16-bit DNG RAW files on supported Camera2 devices.
