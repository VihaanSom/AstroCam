package com.astrocam;

import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.media.Image;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.exifinterface.media.ExifInterface;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public class PhotoSaver {

    private static final String TAG = "PhotoSaver";
    private static final long MIN_FREE_BYTES_RAW = 100L * 1024L * 1024L;   // 100 MB safety floor for DNG
    private static final long MIN_FREE_BYTES_JPEG = 20L * 1024L * 1024L;   // 20 MB safety floor for JPEG

    private final SaveDestinationGateway gateway;
    private final StorageLocationStore store;
    private final ExecutorService diskExecutor;
    private final Executor callbackExecutor;
    private volatile FallbackListener fallbackListener;

    public interface OnSaveListener {
        void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes);
        void onError(String error, Throwable t);
    }

    public interface FallbackListener {
        void onFallbackToDefaultStorage(String filename, boolean isRaw, String reason);
    }

    interface StreamWriter {
        void write(OutputStream out) throws IOException;
    }

    public PhotoSaver(Context context) {
        Context appContext = context.getApplicationContext();
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        this.gateway = new AndroidSaveDestinationGateway(appContext);
        this.store = new StorageLocationStore.SharedPreferencesStorageLocationStore(appContext);
        this.diskExecutor = Executors.newSingleThreadExecutor();
        this.callbackExecutor = new Executor() {
            @Override
            public void execute(Runnable command) {
                mainHandler.post(command);
            }
        };
    }

    PhotoSaver(SaveDestinationGateway gateway,
               StorageLocationStore store,
               ExecutorService diskExecutor,
               Executor callbackExecutor) {
        this.gateway = gateway;
        this.store = store;
        this.diskExecutor = diskExecutor;
        this.callbackExecutor = callbackExecutor;
    }

    public void setFallbackListener(FallbackListener listener) {
        this.fallbackListener = listener;
    }

    public StorageLocationStore getStorageLocationStore() {
        return store;
    }

    public boolean isExternalLocationConfigured() {
        String treeUri = store.getTreeUri();
        return treeUri != null && !treeUri.isEmpty();
    }

    public boolean isExternalLocationAvailable() {
        String treeUri = store.getTreeUri();
        return treeUri != null && !treeUri.isEmpty() && gateway.isExternalAvailable(treeUri);
    }

    /**
     * Checks whether sufficient storage is available before triggering a capture.
     * If an external storage location is configured and available, checks external space;
     * otherwise evaluates default internal storage so capture is not blocked by a disconnected drive.
     */
    public boolean hasSufficientStorage(boolean isRaw) {
        long required = isRaw ? MIN_FREE_BYTES_RAW : MIN_FREE_BYTES_JPEG;
        String treeUri = store.getTreeUri();
        if (treeUri != null && !treeUri.isEmpty() && gateway.isExternalAvailable(treeUri)) {
            return gateway.hasSufficientExternalSpace(treeUri, required);
        }
        return gateway.hasSufficientInternalSpace(required);
    }

    public void saveJpeg(final Image image, final int orientation, final OnSaveListener listener) {
        try {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            saveJpegBytes(bytes, orientation, listener);
        } catch (Exception e) {
            Log.e(TAG, "Error extracting JPEG buffer", e);
            postError(listener, "Failed to read JPEG buffer: " + e.getMessage(), e);
        } finally {
            if (image != null) {
                try {
                    image.close();
                } catch (Exception ignored) {}
            }
        }
    }

    public void saveJpegBytes(final byte[] bytes, final int orientation, final OnSaveListener listener) {
        if (bytes == null) {
            postError(listener, "Empty JPEG buffer.", null);
            return;
        }
        try {
            diskExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    String filename = "AstroCam_" + createTimestamp() + ".jpg";
                    saveWithFallback(filename, "image/jpeg", orientation, false, new StreamWriter() {
                        @Override
                        public void write(OutputStream out) throws IOException {
                            out.write(bytes);
                        }
                    }, listener);
                }
            });
        } catch (RejectedExecutionException e) {
            postError(listener, "Photo saver executor is shutting down.", e);
        }
    }

    public void saveRawDng(final Image rawImage,
                           final CameraCharacteristics characteristics,
                           final CaptureResult captureResult,
                           final int orientation,
                           final OnSaveListener listener) {
        saveRawDng(rawImage, characteristics, captureResult, orientation, null, listener);
    }

    public void saveRawDng(final Image rawImage,
                           final CameraCharacteristics characteristics,
                           final CaptureResult captureResult,
                           final int orientation,
                           final Bitmap thumbnail,
                           final OnSaveListener listener) {
        try {
            diskExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        String filename = "AstroCam_" + createTimestamp() + ".dng";
                        final int exifOrientation = toExifOrientation(orientation);
                        saveWithFallback(filename, "image/x-adobe-dng", -1, true, new StreamWriter() {
                            @Override
                            public void write(OutputStream out) throws IOException {
                                rewindImagePlanes(rawImage);
                                DngCreator dngCreator = null;
                                try {
                                    dngCreator = new DngCreator(characteristics, captureResult);
                                    dngCreator.setOrientation(exifOrientation);

                                    // Embed clean ISP-demosaiced thumbnail when provided (RAW+JPEG mode).
                                    // In genuine RAW-only mode, thumbnail is null so no JPEG decode occurs.
                                    if (thumbnail != null && !thumbnail.isRecycled()) {
                                        Bitmap smallThumbnail = null;
                                        try {
                                            int maxDim = DngCreator.MAX_THUMBNAIL_DIMENSION; // 256px max
                                            int tw = thumbnail.getWidth();
                                            int th = thumbnail.getHeight();
                                            if (tw > maxDim || th > maxDim) {
                                                float ratio = Math.min((float) maxDim / tw, (float) maxDim / th);
                                                int dstW = Math.max(1, Math.round(tw * ratio));
                                                int dstH = Math.max(1, Math.round(th * ratio));
                                                smallThumbnail = Bitmap.createScaledBitmap(thumbnail, dstW, dstH, true);
                                                dngCreator.setThumbnail(smallThumbnail);
                                            } else {
                                                dngCreator.setThumbnail(thumbnail);
                                            }
                                        } catch (Exception thumbEx) {
                                            Log.w(TAG, "Could not set DNG thumbnail", thumbEx);
                                        } finally {
                                            if (smallThumbnail != null && smallThumbnail != thumbnail) {
                                                smallThumbnail.recycle();
                                            }
                                        }
                                    }

                                    dngCreator.writeImage(out, rawImage);
                                } finally {
                                    if (dngCreator != null) {
                                        try {
                                            dngCreator.close();
                                        } catch (Exception ignored) {}
                                    }
                                }
                            }
                        }, listener);
                    } finally {
                        if (thumbnail != null && !thumbnail.isRecycled()) {
                            thumbnail.recycle();
                        }
                        if (rawImage != null) {
                            try {
                                rawImage.close();
                            } catch (Exception ignored) {}
                        }
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            if (thumbnail != null && !thumbnail.isRecycled()) {
                thumbnail.recycle();
            }
            if (rawImage != null) {
                try {
                    rawImage.close();
                } catch (Exception ignored) {}
            }
            postError(listener, "Photo saver executor is shutting down.", e);
        }
    }

    void saveWithFallback(final String filename,
                          final String mimeType,
                          final int orientation,
                          final boolean isRaw,
                          final StreamWriter writer,
                          final OnSaveListener listener) {
        String treeUri = store.getTreeUri();
        SaveDestinationGateway.OutputTarget savedTarget = null;
        long savedBytes = 0L;
        String fallbackReason = null;

        if (treeUri != null && !treeUri.isEmpty()) {
            if (!gateway.isExternalAvailable(treeUri)) {
                fallbackReason = "External storage is unavailable";
            } else {
                SaveDestinationGateway.OutputTarget extTarget = null;
                try {
                    extTarget = gateway.openExternalTarget(treeUri, filename, mimeType);
                    if (extTarget == null || extTarget.stream == null) {
                        throw new IOException("External storage stream unavailable");
                    }
                    CountingOutputStream countingOut = new CountingOutputStream(extTarget.stream);
                    BufferedOutputStream bos = new BufferedOutputStream(countingOut, 65536);
                    writer.write(bos);
                    bos.flush();
                    bos.close();
                    gateway.commitTarget(extTarget);
                    savedTarget = extTarget;
                    savedBytes = countingOut.getBytesWritten();
                } catch (Exception e) {
                    Log.w(TAG, "External save failed; falling back to default internal storage", e);
                    gateway.abortTarget(extTarget);
                    fallbackReason = (e.getMessage() != null && !e.getMessage().isEmpty())
                            ? e.getMessage()
                            : e.getClass().getSimpleName();
                }
            }
        }

        if (savedTarget == null) {
            SaveDestinationGateway.OutputTarget intTarget = null;
            try {
                intTarget = gateway.openInternalTarget(filename, mimeType, orientation);
                if (intTarget == null || intTarget.stream == null) {
                    throw new IOException("Internal storage stream unavailable");
                }
                CountingOutputStream countingOut = new CountingOutputStream(intTarget.stream);
                BufferedOutputStream bos = new BufferedOutputStream(countingOut, 65536);
                writer.write(bos);
                bos.flush();
                bos.close();
                gateway.commitTarget(intTarget);
                savedTarget = intTarget;
                savedBytes = countingOut.getBytesWritten();
            } catch (Exception e) {
                Log.e(TAG, "Error saving image to internal storage", e);
                gateway.abortTarget(intTarget);
                postError(listener, "Failed to save " + (isRaw ? "RAW (DNG)" : "JPEG") + ": " + e.getMessage(), e);
                return;
            }
        }

        final String finalName = (savedTarget.actualFilename != null && !savedTarget.actualFilename.isEmpty())
                ? savedTarget.actualFilename
                : filename;
        final Uri finalUri = savedTarget.androidUri;
        final long finalBytes = savedBytes;
        final String finalFallbackReason = fallbackReason;
        final FallbackListener currentFallbackListener = this.fallbackListener;

        if (finalFallbackReason != null && currentFallbackListener != null) {
            callbackExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    currentFallbackListener.onFallbackToDefaultStorage(finalName, isRaw, finalFallbackReason);
                }
            });
        }

        if (listener != null) {
            callbackExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    listener.onPhotoSaved(finalUri, finalName, isRaw, finalBytes);
                }
            });
        }
    }

    private static String createTimestamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
    }

    private static int toExifOrientation(int orientation) {
        switch (orientation) {
            case 90:
                return ExifInterface.ORIENTATION_ROTATE_90;
            case 180:
                return ExifInterface.ORIENTATION_ROTATE_180;
            case 270:
                return ExifInterface.ORIENTATION_ROTATE_270;
            default:
                return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static void rewindImagePlanes(Image image) {
        if (image == null) {
            return;
        }
        Image.Plane[] planes = image.getPlanes();
        if (planes == null) {
            return;
        }
        for (Image.Plane plane : planes) {
            if (plane != null) {
                ByteBuffer buf = plane.getBuffer();
                if (buf != null) {
                    buf.rewind();
                }
            }
        }
    }

    private void postError(final OnSaveListener listener, final String msg, final Throwable t) {
        if (listener == null) {
            return;
        }
        callbackExecutor.execute(new Runnable() {
            @Override
            public void run() {
                listener.onError(msg, t);
            }
        });
    }

    public void release() {
        diskExecutor.shutdown();
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private long bytesWritten = 0L;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            bytesWritten++;
        }

        @Override
        public void write(byte[] b) throws IOException {
            delegate.write(b);
            bytesWritten += b.length;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            bytesWritten += len;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        long getBytesWritten() {
            return bytesWritten;
        }
    }
}
