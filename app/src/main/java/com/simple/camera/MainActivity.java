package com.simple.camera;

import android.Manifest;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final int STATE_PREVIEW = 0;
    private static final int STATE_WAITING_LOCK = 1;
    private static final int STATE_WAITING_PRECAPTURE = 2;
    private static final int STATE_WAITING_NON_PRECAPTURE = 3;
    private static final int STATE_PICTURE_TAKEN = 4;

    private FrameLayout previewContainer;
    private TextureView textureView;
    private OverlayView overlayView;
    private View flashOverlay;
    private TextView countdownText;
    private ImageView galleryThumb;
    private TextView btnFlash, btnTimer, btnGrid;
    private TextView modePhoto, modeRaw;

    private CameraManager cameraManager;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CameraCharacteristics cameraChars;
    private CaptureRequest.Builder previewBuilder;
    private ImageReader captureReader;

    private HandlerThread bgThread;
    private Handler bgHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService saveExecutor = Executors.newSingleThreadExecutor();

    private String cameraId;
    private int lensFacing = CameraCharacteristics.LENS_FACING_BACK;
    private Size previewSize;
    private boolean isRawSupported = false;
    private boolean hasOis = false;
    private boolean rawMode = false;

    private int flashState = 0; // 0=OFF, 1=ON, 2=TORCH
    private int timerSeconds = 0; // 0, 3, 10
    private float maxDigitalZoom = 1f;
    private float currentZoom = 1f;
    private int captureState = STATE_PREVIEW;
    private boolean isCapturing = false;
    private Uri lastSavedUri;

    private Image pendingRawImage;
    private TotalCaptureResult pendingRawResult;
    private final List<int[]> burstFrames = new ArrayList<>(3);
    private int burstWidth = 0;
    private int burstHeight = 0;
    private ScaleGestureDetector scaleDetector;

    private final Runnable afTimeoutRunnable = () -> {
        if (captureState == STATE_WAITING_LOCK
                || captureState == STATE_WAITING_PRECAPTURE
                || captureState == STATE_WAITING_NON_PRECAPTURE) {
            captureState = STATE_PICTURE_TAKEN;
            captureStillPicture();
        }
    };

    private final Runnable resetRegionsRunnable = () -> {
        if (previewBuilder != null && captureSession != null && !isCapturing) {
            previewBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, null);
            previewBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, null);
            updateRepeatingRequest();
        }
    };

    private final ActivityResultLauncher<String> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) openCameraIfReady();
                else {
                    Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show();
                    finish();
                }
            });

    private final TextureView.SurfaceTextureListener textureListener =
            new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(@NonNull SurfaceTexture s, int w, int h) {
                    openCameraIfReady();
                }

                @Override
                public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture s, int w, int h) {
                    fitPreviewContainer();
                }

                @Override
                public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture s) {
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(@NonNull SurfaceTexture s) {}
            };

    private final CameraCaptureSession.CaptureCallback sessionCallback =
            new CameraCaptureSession.CaptureCallback() {
                private void process(CaptureResult result) {
                    switch (captureState) {
                        case STATE_WAITING_LOCK: {
                            Integer afState = result.get(CaptureResult.CONTROL_AF_STATE);
                            if (afState == null) {
                                captureState = STATE_PICTURE_TAKEN;
                                captureStillPicture();
                            } else if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                                    || afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                                    || afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED) {
                                Integer aeState = result.get(CaptureResult.CONTROL_AE_STATE);
                                if (aeState == null || aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED) {
                                    captureState = STATE_PICTURE_TAKEN;
                                    captureStillPicture();
                                } else {
                                    runPrecaptureSequence();
                                }
                            }
                            break;
                        }
                        case STATE_WAITING_PRECAPTURE: {
                            Integer aeState = result.get(CaptureResult.CONTROL_AE_STATE);
                            if (aeState == null
                                    || aeState == CaptureResult.CONTROL_AE_STATE_PRECAPTURE
                                    || aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED) {
                                captureState = STATE_WAITING_NON_PRECAPTURE;
                            }
                            break;
                        }
                        case STATE_WAITING_NON_PRECAPTURE: {
                            Integer aeState = result.get(CaptureResult.CONTROL_AE_STATE);
                            if (aeState == null || aeState != CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                                captureState = STATE_PICTURE_TAKEN;
                                captureStillPicture();
                            }
                            break;
                        }
                    }
                }

                @Override
                public void onCaptureProgressed(@NonNull CameraCaptureSession session,
                                                @NonNull CaptureRequest request,
                                                @NonNull CaptureResult partialResult) {
                    process(partialResult);
                }

                @Override
                public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                                               @NonNull CaptureRequest request,
                                               @NonNull TotalCaptureResult result) {
                    process(result);
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        cameraManager = (CameraManager) getSystemService(CAMERA_SERVICE);
        previewContainer = findViewById(R.id.previewContainer);
        textureView = findViewById(R.id.textureView);
        overlayView = findViewById(R.id.overlayView);
        flashOverlay = findViewById(R.id.flashOverlay);
        countdownText = findViewById(R.id.countdownText);
        galleryThumb = findViewById(R.id.galleryThumb);
        btnFlash = findViewById(R.id.btnFlash);
        btnTimer = findViewById(R.id.btnTimer);
        btnGrid = findViewById(R.id.btnGrid);
        modePhoto = findViewById(R.id.modePhoto);
        modeRaw = findViewById(R.id.modeRaw);

        setupListeners();
    }

    private void setupListeners() {
        findViewById(R.id.captureButton).setOnClickListener(v -> {
            if (isCapturing) return;
            if (timerSeconds > 0) runCountdown(timerSeconds);
            else lockFocusAndShoot();
        });
        findViewById(R.id.switchButton).setOnClickListener(v -> switchCamera());
        galleryThumb.setOnClickListener(v -> openGallery());

        btnFlash.setOnClickListener(v -> {
            flashState = (flashState + 1) % 3;
            String[] labels = {"FLASH: OFF", "FLASH: ON", "TORCH"};
            btnFlash.setText(labels[flashState]);
            btnFlash.setTextColor(flashState == 0 ? Color.WHITE : Color.parseColor("#FFD600"));
            updateRepeatingRequest();
        });

        btnTimer.setOnClickListener(v -> {
            if (timerSeconds == 0) timerSeconds = 3;
            else if (timerSeconds == 3) timerSeconds = 10;
            else timerSeconds = 0;
            btnTimer.setText(timerSeconds == 0 ? "TIMER: OFF" : "TIMER: " + timerSeconds + "s");
            btnTimer.setTextColor(timerSeconds == 0 ? Color.WHITE : Color.parseColor("#FFD600"));
        });

        btnGrid.setOnClickListener(v -> {
            boolean next = !overlayView.isShowGrid();
            overlayView.setShowGrid(next);
            btnGrid.setTextColor(next ? Color.parseColor("#FFD600") : Color.parseColor("#AAAAAA"));
        });

        modePhoto.setOnClickListener(v -> setMode(false));
        modeRaw.setOnClickListener(v -> setMode(true));

        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                currentZoom = Math.max(1f, Math.min(maxDigitalZoom, currentZoom * detector.getScaleFactor()));
                updateRepeatingRequest();
                return true;
            }
        });

        textureView.setOnTouchListener((v, event) -> {
            scaleDetector.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_UP && !scaleDetector.isInProgress()
                    && event.getPointerCount() == 1) {
                triggerTapToFocus(event.getX(), event.getY());
            }
            return true;
        });
    }

    private void setMode(boolean useRaw) {
        if (useRaw && !isRawSupported) {
            Toast.makeText(this, "RAW not supported on this camera", Toast.LENGTH_SHORT).show();
            return;
        }
        if (rawMode == useRaw) return;
        rawMode = useRaw;
        modePhoto.setTextColor(rawMode ? Color.parseColor("#AAAAAA") : Color.parseColor("#FFD600"));
        modeRaw.setTextColor(rawMode ? Color.parseColor("#FFD600") : Color.parseColor("#AAAAAA"));
        if (cameraDevice != null) {
            reconfigureSession();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        bgThread = new HandlerThread("CamBg");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
        if (textureView.isAvailable()) openCameraIfReady();
        else textureView.setSurfaceTextureListener(textureListener);
    }

    @Override
    protected void onPause() {
        mainHandler.removeCallbacksAndMessages(null);
        closeCamera();
        if (bgThread != null) {
            bgThread.quitSafely();
            try { bgThread.join(); } catch (InterruptedException ignored) {}
            bgThread = null;
            bgHandler = null;
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        saveExecutor.shutdownNow();
        super.onDestroy();
    }

    private void openCameraIfReady() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(Manifest.permission.CAMERA);
            return;
        }
        if (textureView.isAvailable()) openCamera();
    }

    private String findCameraId(int facing) throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
            Integer f = c.get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == facing) return id;
        }
        return null;
    }

    private boolean supportsRaw(CameraCharacteristics chars) {
        int[] caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return false;
        for (int c : caps) {
            if (c == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) return true;
        }
        return false;
    }

    private boolean checkOisSupport(CameraCharacteristics chars) {
        int[] oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (oisModes == null) return false;
        for (int m : oisModes) {
            if (m == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) return true;
        }
        return false;
    }

    private void openCamera() {
        closeCamera();
        try {
            cameraId = findCameraId(lensFacing);
            if (cameraId == null) return;

            cameraChars = cameraManager.getCameraCharacteristics(cameraId);
            hasOis = checkOisSupport(cameraChars);
            Float maxZoom = cameraChars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxDigitalZoom = (maxZoom != null && maxZoom > 1f) ? maxZoom : 1f;
            currentZoom = 1f;

            StreamConfigurationMap map = cameraChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) return;

            Size[] rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR);
            isRawSupported = supportsRaw(cameraChars) && rawSizes != null && rawSizes.length > 0;
            if (rawMode && !isRawSupported) {
                rawMode = false;
                runOnUiThread(() -> {
                    modePhoto.setTextColor(Color.parseColor("#FFD600"));
                    modeRaw.setTextColor(Color.parseColor("#AAAAAA"));
                });
            }

            Size jpegMax = CameraUtils.chooseLargestSize(map.getOutputSizes(ImageFormat.JPEG));
            previewSize = CameraUtils.chooseBestSizeWithMaxDim(
                    map.getOutputSizes(SurfaceTexture.class), jpegMax, 1920);
            runOnUiThread(this::fitPreviewContainer);

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) return;

            cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    cameraDevice = camera;
                    reconfigureSession();
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    camera.close();
                    cameraDevice = null;
                }
            }, bgHandler);

        } catch (CameraAccessException e) {
            Toast.makeText(this, "Camera error: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void reconfigureSession() {
        if (cameraDevice == null || !textureView.isAvailable() || cameraChars == null) return;
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
            if (captureReader != null) {
                captureReader.close();
                captureReader = null;
            }

            StreamConfigurationMap map = cameraChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) return;

            if (rawMode && isRawSupported) {
                Size rawSize = CameraUtils.chooseLargestSize(map.getOutputSizes(ImageFormat.RAW_SENSOR));
                captureReader = ImageReader.newInstance(
                        rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR, 2);
            } else {
                Size yuvMax = CameraUtils.chooseLargestSize(map.getOutputSizes(ImageFormat.YUV_420_888));
                Size yuvSize = CameraUtils.chooseBestSizeWithMaxDim(
                        map.getOutputSizes(ImageFormat.YUV_420_888), yuvMax, 4096);
                captureReader = ImageReader.newInstance(
                        yuvSize.getWidth(), yuvSize.getHeight(), ImageFormat.YUV_420_888, 4);
            }
            captureReader.setOnImageAvailableListener(this::onCaptureImage, bgHandler);

            SurfaceTexture st = textureView.getSurfaceTexture();
            if (st == null) return;
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(st);

            previewBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewBuilder.addTarget(previewSurface);
            applyControls(previewBuilder, true);

            cameraDevice.createCaptureSession(
                    Arrays.asList(previewSurface, captureReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            if (cameraDevice == null) return;
                            captureSession = session;
                            captureState = STATE_PREVIEW;
                            updateRepeatingRequest();
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                    "Preview setup failed", Toast.LENGTH_SHORT).show());
                        }
                    }, bgHandler);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void updateRepeatingRequest() {
        if (captureSession == null || previewBuilder == null) return;
        try {
            applyControls(previewBuilder, true);
            captureSession.setRepeatingRequest(previewBuilder.build(), sessionCallback, bgHandler);
        } catch (Exception ignored) {}
    }

    private void applyControls(CaptureRequest.Builder b, boolean isPreview) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_EFFECT_MODE, CameraMetadata.CONTROL_EFFECT_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO);

        if (hasOis) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        } else {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        }

        if (!isPreview && !rawMode) {
            b.set(CaptureRequest.CONTROL_ENABLE_ZSL, true);
        }

        if (rawMode) {
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF);
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF);
        } else if (!isPreview) {
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY);
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY);
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY);
            b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY);
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY);
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY);
        } else {
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST);
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST);
        }

        if (flashState == 2) {
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH);
        } else if (flashState == 1 && !isPreview) {
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE);
        } else {
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);
        }

        if (cameraChars != null && currentZoom > 1f) {
            Rect active = cameraChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (active != null) {
                int cropW = Math.round(active.width() / currentZoom);
                int cropH = Math.round(active.height() / currentZoom);
                int x = (active.width() - cropW) / 2;
                int y = (active.height() - cropH) / 2;
                b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(x, y, x + cropW, y + cropH));
            }
        }
    }

    private void triggerTapToFocus(float vx, float vy) {
        if (cameraChars == null || captureSession == null || previewBuilder == null) return;
        overlayView.showFocusRing(vx, vy);
        Rect active = cameraChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (active == null || textureView.getWidth() == 0 || textureView.getHeight() == 0) return;

        float nx = Math.max(0f, Math.min(1f, vx / textureView.getWidth()));
        float ny = Math.max(0f, Math.min(1f, vy / textureView.getHeight()));
        if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            nx = 1f - nx;
        }
        Integer sensorOri = cameraChars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int ori = sensorOri != null ? sensorOri : 90;
        float sxNorm, syNorm;
        switch (ori) {
            case 270:
                sxNorm = 1f - ny;
                syNorm = nx;
                break;
            case 180:
                sxNorm = 1f - nx;
                syNorm = 1f - ny;
                break;
            case 0:
                sxNorm = nx;
                syNorm = ny;
                break;
            default: // 90
                sxNorm = ny;
                syNorm = 1f - nx;
                break;
        }

        int sx = Math.round(sxNorm * active.width());
        int sy = Math.round(syNorm * active.height());
        int half = 120;
        Rect rect = new Rect(
                Math.max(0, sx - half),
                Math.max(0, sy - half),
                Math.min(active.width(), sx + half),
                Math.min(active.height(), sy + half));

        MeteringRectangle[] regions = {new MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)};
        try {
            previewBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
            previewBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            captureSession.capture(previewBuilder.build(), sessionCallback, bgHandler);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            updateRepeatingRequest();

            mainHandler.removeCallbacks(resetRegionsRunnable);
            mainHandler.postDelayed(resetRegionsRunnable, 4000);
        } catch (Exception ignored) {}
    }

    private void runCountdown(int secs) {
        countdownText.setVisibility(View.VISIBLE);
        countdownText.setText(String.valueOf(secs));
        if (secs <= 1) {
            mainHandler.postDelayed(() -> {
                countdownText.setVisibility(View.GONE);
                lockFocusAndShoot();
            }, 1000);
        } else {
            mainHandler.postDelayed(() -> runCountdown(secs - 1), 1000);
        }
    }

    private void lockFocusAndShoot() {
        if (cameraDevice == null || captureSession == null || previewBuilder == null || isCapturing) return;
        isCapturing = true;
        try {
            captureState = STATE_WAITING_LOCK;
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            captureSession.capture(previewBuilder.build(), sessionCallback, bgHandler);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            mainHandler.removeCallbacks(afTimeoutRunnable);
            mainHandler.postDelayed(afTimeoutRunnable, 650);
        } catch (Exception e) {
            captureStillPicture();
        }
    }

    private void runPrecaptureSequence() {
        if (captureSession == null || previewBuilder == null) return;
        try {
            captureState = STATE_WAITING_PRECAPTURE;
            previewBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            captureSession.capture(previewBuilder.build(), sessionCallback, bgHandler);
            previewBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
        } catch (Exception e) {
            captureStillPicture();
        }
    }

    private void captureStillPicture() {
        mainHandler.removeCallbacks(afTimeoutRunnable);
        if (cameraDevice == null || captureSession == null || captureReader == null) {
            isCapturing = false;
            return;
        }
        runOnUiThread(this::showShutterFlash);

        try {
            captureSession.stopRepeating();
            if (rawMode) {
                CaptureRequest.Builder cb = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                cb.addTarget(captureReader.getSurface());
                applyControls(cb, false);
                captureSession.capture(cb.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                                                   @NonNull CaptureRequest request,
                                                   @NonNull TotalCaptureResult result) {
                        pendingRawResult = result;
                        tryWritePendingRaw();
                        unlockFocus();
                    }

                    @Override
                    public void onCaptureFailed(@NonNull CameraCaptureSession session,
                                                @NonNull CaptureRequest request,
                                                @NonNull CaptureFailure failure) {
                        if (pendingRawImage != null) {
                            pendingRawImage.close();
                            pendingRawImage = null;
                        }
                        pendingRawResult = null;
                        isCapturing = false;
                        unlockFocus();
                    }
                }, bgHandler);
            } else {
                burstFrames.clear();
                // Google HDR+ style: lock AE & AWB across all 3 burst frames for zero flicker/lag
                List<CaptureRequest> burstReqs = new ArrayList<>(3);
                for (int i = 0; i < 3; i++) {
                    CaptureRequest.Builder cb =
                            cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                    cb.addTarget(captureReader.getSurface());
                    applyControls(cb, false);
                    cb.set(CaptureRequest.CONTROL_AE_LOCK, true);
                    cb.set(CaptureRequest.CONTROL_AWB_LOCK, true);
                    burstReqs.add(cb.build());
                }

                captureSession.captureBurst(burstReqs, new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureSequenceCompleted(@NonNull CameraCaptureSession session,
                                                           int sequenceId, long frameNumber) {
                        unlockFocus();
                    }

                    @Override
                    public void onCaptureFailed(@NonNull CameraCaptureSession session,
                                                @NonNull CaptureRequest request,
                                                @NonNull CaptureFailure failure) {
                        burstFrames.clear();
                        isCapturing = false;
                        unlockFocus();
                    }
                }, bgHandler);
            }
        } catch (Exception e) {
            isCapturing = false;
            unlockFocus();
        }
    }

    private void unlockFocus() {
        if (captureSession == null || previewBuilder == null) return;
        try {
            captureState = STATE_PREVIEW;
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            captureSession.capture(previewBuilder.build(), sessionCallback, bgHandler);
            previewBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            updateRepeatingRequest();
        } catch (Exception ignored) {}
    }

    private void onCaptureImage(ImageReader reader) {
        Image img = reader.acquireNextImage();
        if (img == null) return;

        if (img.getFormat() == ImageFormat.RAW_SENSOR) {
            if (pendingRawImage != null) pendingRawImage.close();
            pendingRawImage = img;
            tryWritePendingRaw();
            return;
        }

        try {
            burstWidth = img.getWidth();
            burstHeight = img.getHeight();
            burstFrames.add(ComputationalPipeline.yuv420ToArgb(img));
        } finally {
            img.close();
        }

        if (burstFrames.size() < 3) return;

        final List<int[]> framesToProcess = new ArrayList<>(burstFrames);
        final int w = burstWidth;
        final int h = burstHeight;
        burstFrames.clear();

        saveExecutor.execute(() -> {
            try {
                int deg = CameraUtils.getJpegOrientation(cameraChars, lensFacing, getDisplayRotationDeg());
                boolean mirror = (lensFacing == CameraCharacteristics.LENS_FACING_FRONT);
                Bitmap finalBmp = ComputationalPipeline.processBurstToBitmap(framesToProcess, w, h, deg, mirror);

                String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/SimpleCamera");

                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri != null && finalBmp != null) {
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        if (os != null) {
                            finalBmp.compress(Bitmap.CompressFormat.JPEG, 98, os);
                        }
                    }
                    Bitmap thumb = Bitmap.createScaledBitmap(finalBmp, 120, 120, true);
                    finalBmp.recycle();

                    runOnUiThread(() -> {
                        lastSavedUri = uri;
                        galleryThumb.setImageBitmap(thumb);
                        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
                    });
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Save failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            } finally {
                isCapturing = false;
            }
        });
    }

    private void tryWritePendingRaw() {
        if (pendingRawImage == null || pendingRawResult == null) return;
        Image img = pendingRawImage;
        TotalCaptureResult res = pendingRawResult;
        pendingRawImage = null;
        pendingRawResult = null;

        try {
            int deg = CameraUtils.getJpegOrientation(cameraChars, lensFacing, getDisplayRotationDeg());
            int exifOri = CameraUtils.degreesToExifOrientation(deg);
            Uri uri = CameraUtils.saveDng(getContentResolver(), cameraChars, res, img, exifOri);
            runOnUiThread(() -> {
                if (uri != null) lastSavedUri = uri;
                Toast.makeText(this, "Saved RAW (.dng)", Toast.LENGTH_SHORT).show();
            });
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(this, "RAW failed: " + e.getMessage(), Toast.LENGTH_SHORT).show());
        } finally {
            img.close();
            isCapturing = false;
        }
    }

    private void openGallery() {
        if (lastSavedUri != null) {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(lastSavedUri, rawMode ? "image/x-adobe-dng" : "image/jpeg");
            view.setPackage("com.simple.gallery");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(view);
                return;
            } catch (Exception ignored) {
                view.setPackage(null);
                try {
                    startActivity(view);
                    return;
                } catch (Exception ignored2) {}
            }
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage("com.simple.gallery");
        if (launch != null) {
            startActivity(launch);
        } else {
            Toast.makeText(this, "No photos yet", Toast.LENGTH_SHORT).show();
        }
    }

    private void switchCamera() {
        int next = (lensFacing == CameraCharacteristics.LENS_FACING_BACK)
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        try {
            if (findCameraId(next) != null) {
                lensFacing = next;
                openCamera();
            }
        } catch (CameraAccessException ignored) {}
    }

    private void fitPreviewContainer() {
        if (previewSize == null || cameraChars == null) return;
        View parent = (View) previewContainer.getParent();
        int pw = parent.getWidth();
        int ph = parent.getHeight();
        if (pw == 0 || ph == 0) return;

        Integer sensorOri = cameraChars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        boolean rotated = sensorOri != null && (sensorOri == 90 || sensorOri == 270);
        float aspect = rotated
                ? (float) previewSize.getHeight() / previewSize.getWidth()
                : (float) previewSize.getWidth() / previewSize.getHeight();

        int tw = pw;
        int th = Math.round(pw / aspect);
        if (th > ph) {
            th = ph;
            tw = Math.round(ph * aspect);
        }
        previewContainer.setLayoutParams(new FrameLayout.LayoutParams(tw, th, Gravity.CENTER));
    }

    private int getDisplayRotationDeg() {
        int rot = getWindowManager().getDefaultDisplay().getRotation();
        switch (rot) {
            case Surface.ROTATION_90: return 90;
            case Surface.ROTATION_180: return 180;
            case Surface.ROTATION_270: return 270;
            default: return 0;
        }
    }

    private void showShutterFlash() {
        flashOverlay.setVisibility(View.VISIBLE);
        flashOverlay.setAlpha(0.65f);
        flashOverlay.animate().alpha(0f).setDuration(140)
                .withEndAction(() -> flashOverlay.setVisibility(View.GONE)).start();
    }

    private void closeCamera() {
        if (pendingRawImage != null) {
            pendingRawImage.close();
            pendingRawImage = null;
        }
        pendingRawResult = null;
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (captureReader != null) {
            captureReader.close();
            captureReader = null;
        }
        captureState = STATE_PREVIEW;
        isCapturing = false;
    }
}
