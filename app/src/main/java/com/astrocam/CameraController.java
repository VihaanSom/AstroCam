package com.astrocam;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.RectF;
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
import android.hardware.camera2.params.RggbChannelVector;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.util.SparseIntArray;
import android.view.Surface;
import android.view.WindowManager;

import androidx.annotation.NonNull;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class CameraController {

    private static final String TAG = "CameraController";

    public enum CaptureFormat {
        JPEG,
        RAW,
        RAW_AND_JPEG
    }

    public interface CameraEventListener {
        void onCameraReady(CameraCapabilities capabilities);
        void onPreviewFrameResult(int iso, long exposureNs, float focusDistance);
        void onCaptureStarted(long estimatedDurationMs);
        void onCaptureMetadata(int appliedIso, long appliedExposureNs, float appliedFocusDistance, boolean oisActive);
        void onCaptureSaved(Uri uri, String filename, boolean isRaw);
        void onCaptureFinished();
        void onError(String message);
    }

    private static final SparseIntArray ORIENTATIONS = new SparseIntArray();
    static {
        ORIENTATIONS.append(Surface.ROTATION_0, 90);
        ORIENTATIONS.append(Surface.ROTATION_90, 0);
        ORIENTATIONS.append(Surface.ROTATION_180, 270);
        ORIENTATIONS.append(Surface.ROTATION_270, 180);
    }

    private final Context context;
    private final CameraManager cameraManager;
    private final PhotoSaver photoSaver;
    private final Handler mainHandler;

    private CameraEventListener eventListener;
    private AutoFitTextureView textureView;

    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder previewRequestBuilder;
    private CaptureRequest previewRequest;

    private ImageReader jpegImageReader;
    private ImageReader rawImageReader;

    private CameraCapabilities currentCapabilities;
    private List<CameraCapabilities> availableCameras = new ArrayList<>();
    private String currentCameraId;

    // Manual Settings
    private CaptureFormat captureFormat = CaptureFormat.RAW_AND_JPEG;
    private int currentIso = -1; // -1 = Auto
    private long currentExposureNs = -1L; // -1 = Auto
    private float currentFocusDistance = -1f; // -1 = Auto focus
    private int currentAwbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO;
    private int currentKelvin = -1; // -1 = Auto AWB
    private volatile int lastAutoIso = 400;
    private volatile long lastAutoExposureNs = 33_333_333L; // ~1/30s fallback
    private volatile long lastPreviewUiNotifyMs = 0L;

    private final Semaphore cameraOpenCloseLock = new Semaphore(1);
    private volatile boolean isCapturing = false;
    private final Object captureSyncObject = new Object();

    public CameraController(Context context, PhotoSaver photoSaver) {
        this.context = context.getApplicationContext();
        this.cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        this.photoSaver = photoSaver;
        this.mainHandler = new Handler(Looper.getMainLooper());
        discoverCameras();
    }

    public void setEventListener(CameraEventListener listener) {
        this.eventListener = listener;
    }

    public void setTextureView(AutoFitTextureView textureView) {
        this.textureView = textureView;
    }

    public void configureTransform(final int viewWidth, final int viewHeight) {
        if (textureView == null || currentCapabilities == null) return;
        if (viewWidth <= 0 || viewHeight <= 0) return;

        Runnable action = new Runnable() {
            @Override
            public void run() {
                if (textureView == null || currentCapabilities == null) return;

                int rotation = getDisplayRotation();
                Matrix matrix = new Matrix();
                RectF viewRect = new RectF(0, 0, viewWidth, viewHeight);
                Size previewSize = currentCapabilities.getPreviewSize();
                if (previewSize == null) return;

                RectF bufferRect = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
                float centerX = viewRect.centerX();
                float centerY = viewRect.centerY();

                if (Surface.ROTATION_90 == rotation || Surface.ROTATION_270 == rotation) {
                    bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY());
                    matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
                    float scale = Math.max(
                            (float) viewHeight / previewSize.getHeight(),
                            (float) viewWidth / previewSize.getWidth());
                    matrix.postScale(scale, scale, centerX, centerY);
                    matrix.postRotate(90 * (rotation - 2), centerX, centerY);
                } else if (Surface.ROTATION_180 == rotation) {
                    matrix.postRotate(180, centerX, centerY);
                }

                // Correct sensor mounting orientation differences across cameras
                // (e.g. Ultra-wide or secondary lenses mounted at 270°, 0°, or 180°)
                Integer sensorOrientation = currentCapabilities.getCharacteristics().get(CameraCharacteristics.SENSOR_ORIENTATION);
                int sensorDeg = (sensorOrientation != null) ? sensorOrientation : 90;
                Integer facing = currentCapabilities.getCharacteristics().get(CameraCharacteristics.LENS_FACING);
                boolean isFront = (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT);

                if (isFront) {
                    matrix.postScale(-1.0f, 1.0f, centerX, centerY);
                    if (sensorDeg == 90) {
                        matrix.postRotate(180, centerX, centerY);
                    }
                } else {
                    if (sensorDeg == 270) {
                        matrix.postRotate(180, centerX, centerY);
                    } else if (sensorDeg == 0) {
                        matrix.postRotate(270, centerX, centerY);
                    } else if (sensorDeg == 180) {
                        matrix.postRotate(90, centerX, centerY);
                    }
                }

                textureView.setTransform(matrix);
            }
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }

    public void discoverCameras() {
        availableCameras.clear();
        try {
            String[] ids = cameraManager.getCameraIdList();
            Log.i(TAG, "CameraManager found camera IDs: " + Arrays.toString(ids));
            for (String id : ids) {
                CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
                CameraCapabilities caps = new CameraCapabilities(id, chars);
                availableCameras.add(caps);
                Log.i(TAG, "Found camera: " + caps.getDisplayName() +
                        ", RAW: " + caps.isRawSupported() +
                        ", ManualSensor: " + caps.isManualSensorSupported() +
                        ", ISO: " + caps.getIsoRange() +
                        ", ExpNs: " + caps.getExposureTimeRangeNs());

                // Expose physical sub-cameras on Android 9+ (API 28+) if available
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        Set<String> physicalIds = chars.getPhysicalCameraIds();
                        if (physicalIds != null && !physicalIds.isEmpty()) {
                            for (String physId : physicalIds) {
                                boolean exists = false;
                                for (CameraCapabilities existing : availableCameras) {
                                    if (existing.getCameraId().equals(physId)) {
                                        exists = true;
                                        break;
                                    }
                                }
                                if (!exists) {
                                    CameraCharacteristics physChars = cameraManager.getCameraCharacteristics(physId);
                                    CameraCapabilities physCaps = new CameraCapabilities(physId, physChars, true);
                                    availableCameras.add(physCaps);
                                    Log.i(TAG, "Added physical sub-camera: " + physCaps.getDisplayName() +
                                            ", RAW: " + physCaps.isRawSupported() +
                                            ", ManualSensor: " + physCaps.isManualSensorSupported());
                                }
                            }
                        }
                    } catch (Exception ex) {
                        Log.w(TAG, "Could not query physical cameras for ID " + id, ex);
                    }
                }
            }
        } catch (CameraAccessException e) {
            Log.e(TAG, "Error discovering cameras", e);
        }

        // Prefer back camera with RAW support if available
        if (currentCameraId == null && !availableCameras.isEmpty()) {
            CameraCapabilities selected = availableCameras.get(0);
            for (CameraCapabilities caps : availableCameras) {
                if (caps.isBackFacing()) {
                    selected = caps;
                    if (caps.isRawSupported()) {
                        break;
                    }
                }
            }
            currentCameraId = selected.getCameraId();
            currentCapabilities = selected;
            Log.i(TAG, "Default camera selected: " + currentCameraId + " (" + selected.getDisplayName() + ")");
        }
    }

    public List<CameraCapabilities> getAvailableCameras() {
        return availableCameras;
    }

    public CameraCapabilities getCurrentCapabilities() {
        return currentCapabilities;
    }

    public void switchCamera(String newCameraId) {
        if (newCameraId.equals(currentCameraId) && cameraDevice != null) return;
        closeCamera();
        currentCameraId = newCameraId;
        for (CameraCapabilities caps : availableCameras) {
            if (caps.getCameraId().equals(newCameraId)) {
                currentCapabilities = caps;
                break;
            }
        }
        // Adjust capture format if RAW is not supported on this camera
        if (currentCapabilities != null && !currentCapabilities.isRawSupported() && captureFormat != CaptureFormat.JPEG) {
            captureFormat = CaptureFormat.JPEG;
        }
        openCamera();
    }

    public void startBackgroundThread() {
        backgroundThread = new HandlerThread("AstroCameraBackground");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
    }

    public void stopBackgroundThread() {
        if (backgroundThread != null) {
            backgroundThread.quitSafely();
            try {
                backgroundThread.join();
                backgroundThread = null;
                backgroundHandler = null;
            } catch (InterruptedException e) {
                Log.e(TAG, "Error stopping background thread", e);
            }
        }
    }

    @SuppressLint("MissingPermission")
    public void openCamera() {
        Log.i(TAG, "openCamera() invoked. currentCameraId=" + currentCameraId +
                ", textureViewAvailable=" + (textureView != null && textureView.isAvailable()));

        if (textureView == null || !textureView.isAvailable()) {
            return;
        }

        if (cameraDevice != null && captureSession != null) {
            return;
        }

        if (currentCameraId == null) {
            postError("No suitable camera found on device.");
            return;
        }

        try {
            if (!cameraOpenCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("Time out waiting to lock camera opening.");
            }

            if (cameraDevice != null) {
                cameraOpenCloseLock.release();
                return;
            }

            // Preserve existing CameraCapabilities entry (e.g. physical sub-camera flag) if already discovered
            CameraCapabilities matched = null;
            for (CameraCapabilities caps : availableCameras) {
                if (caps.getCameraId().equals(currentCameraId)) {
                    matched = caps;
                    break;
                }
            }
            if (matched != null) {
                currentCapabilities = matched;
            } else {
                CameraCharacteristics characteristics = cameraManager.getCameraCharacteristics(currentCameraId);
                currentCapabilities = new CameraCapabilities(currentCameraId, characteristics);
            }

            Size previewSize = currentCapabilities.getPreviewSize();
            Log.i(TAG, "Configuring previewSize: " + previewSize.getWidth() + "x" + previewSize.getHeight());
            textureView.setAspectRatio(previewSize.getHeight(), previewSize.getWidth());
            if (textureView.getWidth() > 0 && textureView.getHeight() > 0) {
                configureTransform(textureView.getWidth(), textureView.getHeight());
            }

            setUpImageReaders(currentCapabilities);

            Log.i(TAG, "Calling cameraManager.openCamera for ID: " + currentCameraId);
            cameraManager.openCamera(currentCameraId, stateCallback, backgroundHandler);

        } catch (CameraAccessException e) {
            Log.e(TAG, "Cannot access camera", e);
            postError("Cannot access camera: " + e.getMessage());
            cameraOpenCloseLock.release();
        } catch (IllegalArgumentException | SecurityException e) {
            Log.e(TAG, "Cannot open camera ID " + currentCameraId, e);
            postError("Cannot open camera (" + currentCameraId + "): " + e.getMessage());
            cameraOpenCloseLock.release();
        } catch (InterruptedException e) {
            postError("Interrupted while opening camera.");
            cameraOpenCloseLock.release();
        }
    }

    private void setUpImageReaders(CameraCapabilities caps) {
        if (jpegImageReader != null) {
            jpegImageReader.close();
            jpegImageReader = null;
        }
        if (rawImageReader != null) {
            rawImageReader.close();
            rawImageReader = null;
        }

        Size jpegSize = caps.getJpegSize();
        jpegImageReader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(), ImageFormat.JPEG, 2);
        jpegImageReader.setOnImageAvailableListener(jpegImageListener, backgroundHandler);

        if (caps.isRawSupported() && caps.getRawSize() != null) {
            Size rawSize = caps.getRawSize();
            rawImageReader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR, 2);
            rawImageReader.setOnImageAvailableListener(rawImageListener, backgroundHandler);
        }
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(@NonNull CameraDevice camera) {
            cameraOpenCloseLock.release();
            cameraDevice = camera;
            createCameraPreviewSession();
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (textureView != null && textureView.getWidth() > 0 && textureView.getHeight() > 0) {
                        configureTransform(textureView.getWidth(), textureView.getHeight());
                    }
                    if (eventListener != null) {
                        eventListener.onCameraReady(currentCapabilities);
                    }
                }
            });
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice camera) {
            cameraOpenCloseLock.release();
            camera.close();
            cameraDevice = null;
            captureSession = null;
            abortActiveCapture("Camera disconnected.", true);
        }

        @Override
        public void onError(@NonNull CameraDevice camera, int error) {
            cameraOpenCloseLock.release();
            camera.close();
            cameraDevice = null;
            captureSession = null;
            abortActiveCapture("Camera device error: " + error, true);
        }
    };

    private void createCameraPreviewSession() {
        try {
            SurfaceTexture texture = textureView.getSurfaceTexture();
            if (texture == null || cameraDevice == null) return;

            Size previewSize = currentCapabilities.getPreviewSize();
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(texture);

            previewRequestBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewRequestBuilder.addTarget(previewSurface);

            List<Surface> surfaces = new ArrayList<>();
            surfaces.add(previewSurface);
            if (jpegImageReader != null) {
                surfaces.add(jpegImageReader.getSurface());
            }
            if (rawImageReader != null) {
                surfaces.add(rawImageReader.getSurface());
            }

            cameraDevice.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    if (cameraDevice == null) return;
                    captureSession = session;
                    applySettingsToPreview();
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    abortActiveCapture("Failed to configure camera preview session.", true);
                }
            }, backgroundHandler);

        } catch (CameraAccessException | IllegalStateException e) {
            postError("Failed to start camera preview: " + e.getMessage());
        }
    }

    public boolean isCameraReady() {
        return cameraDevice != null && captureSession != null && currentCapabilities != null;
    }

    public void applySettingsToPreview() {
        if (captureSession == null || previewRequestBuilder == null || cameraDevice == null || currentCapabilities == null) return;

        try {
            // Apply Manual vs Auto Exposure
            if (currentIso > 0 || currentExposureNs > 0) {
                if (currentCapabilities.isManualSensorSupported()) {
                    previewRequestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                    int isoToSet = (currentIso > 0) ? currentIso : Math.max(1, lastAutoIso);
                    previewRequestBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, isoToSet);

                    long expToSet = (currentExposureNs > 0) ? currentExposureNs : Math.max(100_000L, lastAutoExposureNs);
                    // Clamp preview exposure to 1/10s (100ms) so preview stays fluid for framing stars
                    long previewExposure = Math.min(expToSet, 100_000_000L);
                    previewRequestBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, previewExposure);
                } else {
                    previewRequestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                }
            } else {
                previewRequestBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            }

            // Apply Manual vs Auto Focus (if focus is manually locked, AF stays OFF)
            if (currentFocusDistance >= 0f && currentCapabilities.isControllableFocusSupported()) {
                previewRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                previewRequestBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance);
            } else {
                previewRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }

            // Apply White Balance
            applyWhiteBalance(previewRequestBuilder);

            // Optical Image Stabilization (OIS) for preview framing
            if (currentCapabilities.isOisSupported()) {
                previewRequestBuilder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
                previewRequestBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            }

            previewRequest = previewRequestBuilder.build();
            captureSession.setRepeatingRequest(previewRequest, previewCaptureCallback, backgroundHandler);

        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "Error applying settings to preview", e);
        }
    }

    private final CameraCaptureSession.CaptureCallback previewCaptureCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                                       @NonNull CaptureRequest request,
                                       @NonNull TotalCaptureResult result) {
            super.onCaptureCompleted(session, request, result);
            Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            Long exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Float focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE);

            if (iso != null && iso > 0) {
                lastAutoIso = iso;
            }
            if (exp != null && exp > 0) {
                lastAutoExposureNs = exp;
            }

            // Throttle UI preview notifications to <= 1 Hz to avoid 30fps main-thread Runnable churn
            long now = SystemClock.elapsedRealtime();
            if (eventListener != null && (now - lastPreviewUiNotifyMs) >= 1000L) {
                lastPreviewUiNotifyMs = now;
                final int finalIso = (iso != null) ? iso : -1;
                final long finalExp = (exp != null) ? exp : -1L;
                final float finalFocus = (focus != null) ? focus : -1f;

                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (eventListener != null) {
                            eventListener.onPreviewFrameResult(finalIso, finalExp, finalFocus);
                        }
                    }
                });
            }
        }
    };

    public enum NoiseReductionProfile {
        STOCK_HQ("Stock HQ"),
        STAR_SAFE("Star-Safe");

        public final String label;
        NoiseReductionProfile(String label) { this.label = label; }
    }

    private NoiseReductionProfile noiseReductionProfile = NoiseReductionProfile.STOCK_HQ;

    public void setNoiseReductionProfile(NoiseReductionProfile profile) {
        this.noiseReductionProfile = profile;
    }

    public NoiseReductionProfile getNoiseReductionProfile() {
        return noiseReductionProfile;
    }

    private int pendingSavesCount = 0;
    private int currentCaptureOrientation = 0;
    private long currentCaptureToken = 0L;
    private TotalCaptureResult lastStillCaptureResult = null;
    private Image pendingRawImage = null;
    private byte[] pendingJpegBytes = null;
    private Bitmap pendingThumbnail = null;
    private boolean isCaptureCompleted = false;
    private boolean requestJpegForDisk = false;
    private boolean requestRawForDisk = false;
    private boolean expectJpegForCurrentShot = false;
    private boolean expectRawForCurrentShot = false;
    private boolean needDngThumbnail = false;
    private boolean jpegReceived = false;
    private boolean rawReceived = false;
    private Runnable captureWatchdogRunnable = null;

    public boolean takePicture() {
        if (cameraDevice == null || captureSession == null || currentCapabilities == null || isCapturing) {
            return false;
        }

        final boolean wantJpeg = (captureFormat == CaptureFormat.JPEG || captureFormat == CaptureFormat.RAW_AND_JPEG);
        final boolean wantRaw = (currentCapabilities.isRawSupported() &&
                (captureFormat == CaptureFormat.RAW || captureFormat == CaptureFormat.RAW_AND_JPEG));

        if (!wantJpeg && !wantRaw) {
            postError("No supported capture output surface available.");
            return false;
        }

        if (!photoSaver.hasSufficientStorage(wantRaw)) {
            postError("Insufficient storage space to save " + (wantRaw ? "RAW DNG" : "JPEG") + " photo.");
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (eventListener != null) {
                        eventListener.onCaptureFinished();
                    }
                }
            });
            return false;
        }

        final long captureToken;
        synchronized (captureSyncObject) {
            if (isCapturing) return false;
            isCapturing = true;
            currentCaptureToken++;
            captureToken = currentCaptureToken;

            resetCaptureResourcesLocked();
            requestJpegForDisk = wantJpeg;
            requestRawForDisk = wantRaw;
            expectJpegForCurrentShot = wantJpeg;
            expectRawForCurrentShot = wantRaw;
            needDngThumbnail = wantJpeg && wantRaw;
            pendingSavesCount = (wantJpeg ? 1 : 0) + (wantRaw ? 1 : 0);
        }

        try {
            final CaptureRequest.Builder captureBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);

            // Genuine RAW-only path: only add JPEG surface when JPEG output is actually requested (JPEG or RAW_AND_JPEG)
            if (wantJpeg && jpegImageReader != null) {
                captureBuilder.addTarget(jpegImageReader.getSurface());
            }
            if (wantRaw && rawImageReader != null) {
                captureBuilder.addTarget(rawImageReader.getSurface());
            }

            // Manual ISO & Exposure
            long expToSet = (currentExposureNs > 0) ? currentExposureNs : Math.max(100_000L, lastAutoExposureNs);
            if ((currentIso > 0 || currentExposureNs > 0) && currentCapabilities.isManualSensorSupported()) {
                captureBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                int isoToSet = (currentIso > 0) ? currentIso : Math.max(1, lastAutoIso);
                captureBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, isoToSet);
                captureBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expToSet);
                // MediaTek Dimensity 7030 / OV50A: add 50ms readout overhead to prevent HAL frame drops
                captureBuilder.set(CaptureRequest.SENSOR_FRAME_DURATION, expToSet + 50_000_000L);
            } else {
                captureBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            }

            // Focus
            if (currentFocusDistance >= 0f && currentCapabilities.isControllableFocusSupported()) {
                captureBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                captureBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, currentFocusDistance);
            } else {
                captureBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }

            // White balance
            applyWhiteBalance(captureBuilder);

            // Optical Image Stabilization (OIS):
            // Enable for exposures < 1s (handheld sharpness).
            // Disable for exposures >= 1s (tripod long-exposure mode to prevent star trailing).
            if (currentCapabilities.isOisSupported()) {
                if (expToSet < 1_000_000_000L) {
                    captureBuilder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
                } else {
                    captureBuilder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
                }
                captureBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            }

            // DNG Metadata Maps & Sensor Corrections (guarded by device capability checks):
            // 1. Lens shading correction map for DngCreator OpcodeList2
            if (currentCapabilities.isLensShadingMapModeSupported(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
                captureBuilder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
            }
            // 2. Hot pixel suppression & map for DngCreator OpcodeList1 (FixBadPixelsList)
            if (currentCapabilities.isHotPixelModeSupported(CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)) {
                captureBuilder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY);
            }
            if (currentCapabilities.isHotPixelMapModeSupported()) {
                captureBuilder.set(CaptureRequest.STATISTICS_HOT_PIXEL_MAP_MODE, true);
            }
            // 3. Chromatic aberration and shading correction (supported on sensor/ISP)
            if (currentCapabilities.isAberrationModeSupported(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)) {
                captureBuilder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY);
            }
            if (currentCapabilities.isShadingModeSupported(CaptureRequest.SHADING_MODE_HIGH_QUALITY)) {
                captureBuilder.set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY);
            }

            // Dynamic Noise Reduction: Stock HQ vs Astro Star-Safe
            if (noiseReductionProfile == NoiseReductionProfile.STAR_SAFE) {
                if (currentCapabilities.isNoiseReductionModeSupported(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)) {
                    captureBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL);
                } else if (currentCapabilities.isNoiseReductionModeSupported(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                    captureBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
                } else if (currentCapabilities.isNoiseReductionModeSupported(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)) {
                    captureBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
                }
            } else {
                if (currentCapabilities.isNoiseReductionModeSupported(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)) {
                    captureBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
                }
            }

            // Orientation calculation (used by both JPEG header and DngCreator EXIF orientation)
            int rotation = getDisplayRotation();
            Integer sensorOrient = currentCapabilities.getCharacteristics().get(CameraCharacteristics.SENSOR_ORIENTATION);
            int sensorOrientation = (sensorOrient != null) ? sensorOrient : 90;
            currentCaptureOrientation = getJpegOrientation(sensorOrientation, rotation);

            // JPEG ISP Quality & Orientation settings (only needed when JPEG surface is targeted)
            if (wantJpeg) {
                captureBuilder.set(CaptureRequest.JPEG_QUALITY, (byte) 100);
                captureBuilder.set(CaptureRequest.JPEG_ORIENTATION, currentCaptureOrientation);
                if (currentCapabilities.isEdgeModeSupported(CaptureRequest.EDGE_MODE_HIGH_QUALITY)) {
                    captureBuilder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY);
                }
                if (currentCapabilities.isTonemapModeSupported(CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)) {
                    captureBuilder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY);
                }
            }

            // Estimated exposure duration in ms for UI countdown
            final long exposureMs = (currentExposureNs > 0) ? (currentExposureNs / 1_000_000L) : 250L;
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (eventListener != null) {
                        eventListener.onCaptureStarted(exposureMs);
                    }
                }
            });

            // Watchdog timer: safety timeout if HAL drops a callback during long exposure.
            // Cancelled as soon as HAL delivers CaptureResult + raw/jpeg images so slow async disk writes won't time out.
            final long timeoutMs = exposureMs + Math.max(8000L, exposureMs / 4 + 6000L);
            cancelWatchdog();
            captureWatchdogRunnable = new Runnable() {
                @Override
                public void run() {
                    boolean timedOut = false;
                    synchronized (captureSyncObject) {
                        if (isCapturing && captureToken == currentCaptureToken) {
                            Log.w(TAG, "Capture watchdog timed out after " + timeoutMs + "ms! Resetting camera state.");
                            currentCaptureToken++;
                            isCapturing = false;
                            pendingSavesCount = 0;
                            resetCaptureResourcesLocked();
                            timedOut = true;
                        }
                    }
                    if (timedOut) {
                        applySettingsToPreview();
                        postError("Capture timed out. Camera pipeline was reset.");
                        notifyCaptureFinished();
                    }
                }
            };
            mainHandler.postDelayed(captureWatchdogRunnable, timeoutMs);

            CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                                               @NonNull CaptureRequest request,
                                               @NonNull TotalCaptureResult result) {
                    // Inspect HAL-applied capture metadata so requested vs applied values can be distinguished
                    Integer resIso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                    Long resExp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    Float resFocus = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
                    Integer resOis = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE);

                    final int appliedIso = (resIso != null) ? resIso : -1;
                    final long appliedExpNs = (resExp != null) ? resExp : -1L;
                    final float appliedFocus = (resFocus != null) ? resFocus : -1f;
                    final boolean oisActive = (resOis != null && resOis == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);

                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (eventListener != null) {
                                eventListener.onCaptureMetadata(appliedIso, appliedExpNs, appliedFocus, oisActive);
                            }
                        }
                    });

                    synchronized (captureSyncObject) {
                        if (captureToken != currentCaptureToken || !isCapturing) {
                            return;
                        }
                        lastStillCaptureResult = result;
                        isCaptureCompleted = true;
                        checkAndProcessPendingCaptures(captureToken);
                    }
                }

                @Override
                public void onCaptureFailed(@NonNull CameraCaptureSession session,
                                            @NonNull CaptureRequest request,
                                            @NonNull CaptureFailure failure) {
                    boolean handled = false;
                    synchronized (captureSyncObject) {
                        if (captureToken == currentCaptureToken && isCapturing) {
                            cancelWatchdog();
                            currentCaptureToken++;
                            isCapturing = false;
                            pendingSavesCount = 0;
                            resetCaptureResourcesLocked();
                            handled = true;
                        }
                    }
                    if (handled) {
                        postError("Capture request failed: reason " + failure.getReason());
                        applySettingsToPreview();
                        notifyCaptureFinished();
                    }
                }
            };

            // Pause preview repeating request during capture to avoid pipeline contention on long exposures
            captureSession.stopRepeating();
            captureSession.capture(captureBuilder.build(), captureCallback, backgroundHandler);
            return true;

        } catch (CameraAccessException | IllegalStateException e) {
            synchronized (captureSyncObject) {
                cancelWatchdog();
                currentCaptureToken++;
                isCapturing = false;
                pendingSavesCount = 0;
                resetCaptureResourcesLocked();
            }
            postError("Failed to trigger photo capture: " + e.getMessage());
            notifyCaptureFinished();
            return false;
        }
    }

    private final ImageReader.OnImageAvailableListener jpegImageListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            Image image = reader.acquireNextImage();
            if (image == null) return;

            final boolean shouldProcess;
            final boolean decodeThumb;
            final long token;
            synchronized (captureSyncObject) {
                shouldProcess = isCapturing && expectJpegForCurrentShot;
                decodeThumb = shouldProcess && needDngThumbnail;
                token = currentCaptureToken;
            }

            if (!shouldProcess) {
                try { image.close(); } catch (Exception ignored) {}
                return;
            }

            byte[] bytes = null;
            Bitmap thumb = null;
            try {
                ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                bytes = new byte[buffer.remaining()];
                buffer.get(bytes);

                // Decode small <=256px thumbnail ONLY in RAW+JPEG mode for DngCreator
                if (decodeThumb) {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                    int sample = 1;
                    while ((opts.outWidth / (sample * 2)) >= 256 && (opts.outHeight / (sample * 2)) >= 256) {
                        sample *= 2;
                    }
                    opts.inJustDecodeBounds = false;
                    opts.inSampleSize = sample;
                    thumb = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                }
            } catch (Exception e) {
                Log.e(TAG, "Error processing JPEG image plane", e);
            } finally {
                try { image.close(); } catch (Exception ignored) {}
            }

            synchronized (captureSyncObject) {
                if (!isCapturing || token != currentCaptureToken) {
                    if (thumb != null && !thumb.isRecycled()) {
                        thumb.recycle();
                    }
                    return;
                }
                if (pendingThumbnail != null && !pendingThumbnail.isRecycled()) {
                    pendingThumbnail.recycle();
                }
                pendingJpegBytes = bytes;
                pendingThumbnail = thumb;
                jpegReceived = true;
                checkAndProcessPendingCaptures(token);
            }
        }
    };

    private final ImageReader.OnImageAvailableListener rawImageListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            Image image = reader.acquireNextImage();
            if (image == null) return;
            synchronized (captureSyncObject) {
                if (!isCapturing || !expectRawForCurrentShot) {
                    try { image.close(); } catch (Exception ignored) {}
                    return;
                }
                if (pendingRawImage != null) {
                    try { pendingRawImage.close(); } catch (Exception ignored) {}
                }
                pendingRawImage = image;
                rawReceived = true;
                checkAndProcessPendingCaptures(currentCaptureToken);
            }
        }
    };

    private void checkAndProcessPendingCaptures(final long token) {
        // Both JPEG and RAW saves MUST wait for onCaptureCompleted (lastStillCaptureResult != null)
        // so preview is never restarted prematurely before capture metadata is complete
        if (!isCaptureCompleted || lastStillCaptureResult == null || token != currentCaptureToken) {
            return;
        }

        // Once HAL has finished delivering CaptureResult and all expected image buffers,
        // cancel the HAL watchdog so async disk writing isn't falsely interrupted on Battery Saver
        boolean allHalOutputsReady = (!expectJpegForCurrentShot || jpegReceived)
                && (!expectRawForCurrentShot || rawReceived);
        if (allHalOutputsReady) {
            cancelWatchdog();
        }

        // Save JPEG
        if (requestJpegForDisk && pendingJpegBytes != null) {
            final byte[] bytesToSave = pendingJpegBytes;
            pendingJpegBytes = null;
            requestJpegForDisk = false;

            photoSaver.saveJpegBytes(bytesToSave, currentCaptureOrientation, new PhotoSaver.OnSaveListener() {
                @Override
                public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                    handlePhotoSaved(token, uri, filename, isRaw);
                }

                @Override
                public void onError(String error, Throwable t) {
                    postError(error);
                    handleSaveFailed(token);
                }
            });
        }

        // Save RAW DNG (if RAW+JPEG, wait until JPEG thumbnail decode finishes; in RAW-only, save immediately)
        if (requestRawForDisk && pendingRawImage != null && (!needDngThumbnail || jpegReceived)) {
            final Image rawImg = pendingRawImage;
            pendingRawImage = null;
            requestRawForDisk = false;
            final TotalCaptureResult res = lastStillCaptureResult;
            final Bitmap thumb = pendingThumbnail;
            pendingThumbnail = null; // Ownership transferred to PhotoSaver

            photoSaver.saveRawDng(rawImg, currentCapabilities.getCharacteristics(), res, currentCaptureOrientation, thumb, new PhotoSaver.OnSaveListener() {
                @Override
                public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                    handlePhotoSaved(token, uri, filename, isRaw);
                }

                @Override
                public void onError(String error, Throwable t) {
                    postError(error);
                    handleSaveFailed(token);
                }
            });
        }
    }

    private void handlePhotoSaved(final long token, Uri uri, String filename, boolean isRaw) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (eventListener != null) {
                    eventListener.onCaptureSaved(uri, filename, isRaw);
                }
            }
        });
        checkAllSavesCompleted(token);
    }

    private void handleSaveFailed(final long token) {
        checkAllSavesCompleted(token);
    }

    private void checkAllSavesCompleted(final long token) {
        boolean finishedAll = false;
        synchronized (captureSyncObject) {
            if (token != currentCaptureToken) {
                return;
            }
            pendingSavesCount--;
            if (pendingSavesCount <= 0) {
                pendingSavesCount = 0;
                isCapturing = false;
                cancelWatchdog();
                resetCaptureResourcesLocked();
                finishedAll = true;
            }
        }
        if (finishedAll) {
            // Resume preview
            applySettingsToPreview();
            notifyCaptureFinished();
        }
    }

    private void cancelWatchdog() {
        if (captureWatchdogRunnable != null) {
            mainHandler.removeCallbacks(captureWatchdogRunnable);
            captureWatchdogRunnable = null;
        }
    }

    private void resetCaptureResourcesLocked() {
        if (pendingRawImage != null) {
            try { pendingRawImage.close(); } catch (Exception ignored) {}
            pendingRawImage = null;
        }
        if (pendingThumbnail != null && !pendingThumbnail.isRecycled()) {
            pendingThumbnail.recycle();
        }
        pendingThumbnail = null;
        pendingJpegBytes = null;
        lastStillCaptureResult = null;
        isCaptureCompleted = false;
        jpegReceived = false;
        rawReceived = false;
        requestJpegForDisk = false;
        requestRawForDisk = false;
        expectJpegForCurrentShot = false;
        expectRawForCurrentShot = false;
        needDngThumbnail = false;
    }

    private void abortActiveCapture(String errorMsg, boolean notifyUi) {
        boolean wasCapturing;
        synchronized (captureSyncObject) {
            cancelWatchdog();
            wasCapturing = isCapturing;
            currentCaptureToken++;
            isCapturing = false;
            pendingSavesCount = 0;
            resetCaptureResourcesLocked();
        }
        if (errorMsg != null) {
            postError(errorMsg);
        }
        if (notifyUi && wasCapturing) {
            notifyCaptureFinished();
        }
    }

    private void notifyCaptureFinished() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (eventListener != null) {
                    eventListener.onCaptureFinished();
                }
            }
        });
    }

    public boolean isCapturing() {
        return isCapturing;
    }

    public void setIso(int iso) {
        this.currentIso = iso;
        applySettingsToPreview();
    }

    public void setShutterSpeed(long exposureNs) {
        this.currentExposureNs = exposureNs;
        applySettingsToPreview();
    }

    public void setFocusDistance(float focusDistance) {
        this.currentFocusDistance = focusDistance;
        applySettingsToPreview();
    }

    public void setInfinityFocus() {
        setFocusDistance(0.0f);
    }

    public void setAutoFocus() {
        setFocusDistance(-1f);
    }

    public void setAwbMode(int awbMode) {
        this.currentKelvin = -1;
        this.currentAwbMode = awbMode;
        applySettingsToPreview();
    }

    public void setKelvin(int kelvin) {
        this.currentKelvin = kelvin;
        applySettingsToPreview();
    }

    public void setAwbAuto() {
        this.currentKelvin = -1;
        this.currentAwbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO;
        applySettingsToPreview();
    }

    public int getCurrentKelvin() {
        return currentKelvin;
    }

    private void applyWhiteBalance(CaptureRequest.Builder builder) {
        if (currentKelvin <= 0) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, currentAwbMode);
        } else {
            if (currentCapabilities != null && currentCapabilities.isAwbOffSupported()) {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF);
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggb(currentKelvin));
            } else {
                int mode;
                if (currentKelvin < 3500) {
                    mode = CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT;
                } else if (currentKelvin < 4800) {
                    mode = CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT;
                } else if (currentKelvin < 6000) {
                    mode = CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT;
                } else if (currentKelvin < 7200) {
                    mode = CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT;
                } else {
                    mode = CameraMetadata.CONTROL_AWB_MODE_SHADE;
                }
                builder.set(CaptureRequest.CONTROL_AWB_MODE, mode);
            }
        }
    }

    public static RggbChannelVector kelvinToRggb(float kelvin) {
        float temp = kelvin / 100.0f;
        float red, green, blue;

        if (temp <= 66f) {
            red = 255f;
        } else {
            float r = temp - 60f;
            red = (float) (329.698727446 * Math.pow(r, -0.1332047592));
            if (red < 0f) red = 0f;
            if (red > 255f) red = 255f;
        }

        if (temp <= 66f) {
            float g = temp;
            green = (float) (99.4708025861 * Math.log(g) - 161.1195681661);
        } else {
            float g = temp - 60f;
            green = (float) (288.1221695283 * Math.pow(g, -0.0755148492));
        }
        if (green < 0f) green = 0f;
        if (green > 255f) green = 255f;

        if (temp >= 66f) {
            blue = 255f;
        } else if (temp <= 19f) {
            blue = 0f;
        } else {
            float b = temp - 10f;
            blue = (float) (138.5177312231 * Math.log(b) - 305.0447927307);
            if (blue < 0f) blue = 0f;
            if (blue > 255f) blue = 255f;
        }

        float factorR = (red > 0f) ? (255f / red) : 1.0f;
        float factorG = 1.0f;
        float factorB = (blue > 0f) ? (255f / blue) : 1.0f;

        return new RggbChannelVector(
                Math.max(1.0f, Math.min(factorR, 4.0f)),
                factorG,
                factorG,
                Math.max(1.0f, Math.min(factorB, 4.0f))
        );
    }

    public void setCaptureFormat(CaptureFormat format) {
        this.captureFormat = format;
    }

    public CaptureFormat getCaptureFormat() {
        return captureFormat;
    }

    public int getCurrentIso() {
        return currentIso;
    }

    public long getCurrentExposureNs() {
        return currentExposureNs;
    }

    public float getCurrentFocusDistance() {
        return currentFocusDistance;
    }

    public int getCurrentAwbMode() {
        return currentAwbMode;
    }

    private int getDisplayRotation() {
        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        return (wm != null && wm.getDefaultDisplay() != null)
                ? wm.getDefaultDisplay().getRotation() : Surface.ROTATION_0;
    }

    private int getJpegOrientation(int sensorOrientation, int deviceOrientation) {
        int surfaceRotation = ORIENTATIONS.get(deviceOrientation);
        return (surfaceRotation + sensorOrientation + 270) % 360;
    }

    public void closeCamera() {
        abortActiveCapture(null, false);
        try {
            cameraOpenCloseLock.acquire();
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
            if (jpegImageReader != null) {
                jpegImageReader.close();
                jpegImageReader = null;
            }
            if (rawImageReader != null) {
                rawImageReader.close();
                rawImageReader = null;
            }
        } catch (InterruptedException e) {
            Log.e(TAG, "Interrupted while closing camera", e);
        } finally {
            cameraOpenCloseLock.release();
        }
    }

    private void postError(final String msg) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (eventListener != null) {
                    eventListener.onError(msg);
                }
            }
        });
    }
}
