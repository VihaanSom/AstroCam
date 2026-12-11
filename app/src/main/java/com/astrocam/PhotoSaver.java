package com.astrocam;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.media.Image;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.MediaStore;
import android.util.Log;
import androidx.exifinterface.media.ExifInterface;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public class PhotoSaver {

    private static final String TAG = "PhotoSaver";
    private static final String FOLDER_NAME = "DCIM/AstroCam";
    private static final long MIN_FREE_BYTES_RAW = 100L * 1024L * 1024L;   // 100 MB safety floor for DNG
    private static final long MIN_FREE_BYTES_JPEG = 20L * 1024L * 1024L;   // 20 MB safety floor for JPEG

    private final Context context;
    private final ExecutorService diskExecutor;
    private final Handler mainHandler;
    private final SimpleDateFormat filenameDateFormat = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US);

    public interface OnSaveListener {
        void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes);
        void onError(String error, Throwable t);
    }

    public PhotoSaver(Context context) {
        this.context = context.getApplicationContext();
        this.diskExecutor = Executors.newSingleThreadExecutor();
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    /**
     * Checks whether sufficient storage is available before triggering a capture.
     */
    public boolean hasSufficientStorage(boolean isRaw) {
        try {
            File path = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            if (path == null || !path.exists()) {
                path = Environment.getExternalStorageDirectory();
            }
            if (path == null || !path.exists()) {
                path = context.getFilesDir();
            }
            StatFs stat = new StatFs(path.getAbsolutePath());
            long availableBytes = stat.getAvailableBytes();
            long required = isRaw ? MIN_FREE_BYTES_RAW : MIN_FREE_BYTES_JPEG;
            return availableBytes >= required;
        } catch (Exception e) {
            // If StatFs cannot be queried on some OEM storage layout, let MediaStore decide
            return true;
        }
    }

    private static class MediaTarget {
        Uri uri;
        OutputStream out;
        File legacyFile;
        ContentValues values;
    }

    private MediaTarget openMediaTarget(ContentResolver resolver, String filename, String mimeType, int orientation) throws IOException {
        MediaTarget target = new MediaTarget();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
        values.put(MediaStore.Images.Media.MIME_TYPE, mimeType);
        if (orientation >= 0) {
            values.put(MediaStore.Images.Media.ORIENTATION, orientation);
        }
        target.values = values;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER_NAME);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            target.uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (target.uri != null) {
                target.out = resolver.openOutputStream(target.uri);
            }
        } else {
            File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            File astroDir = new File(dcim, "AstroCam");
            if (!astroDir.exists() && !astroDir.mkdirs()) {
                throw new IOException("Could not create directory: " + astroDir.getAbsolutePath());
            }
            File file = new File(astroDir, filename);
            target.legacyFile = file;
            values.put(MediaStore.Images.Media.DATA, file.getAbsolutePath());
            target.out = new FileOutputStream(file);
            target.uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        }
        return target;
    }

    private void publishMediaTarget(ContentResolver resolver, MediaTarget target) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.uri != null) {
            target.values.clear();
            target.values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(target.uri, target.values, null, null);
        }
    }

    private void cleanupFailedMediaTarget(ContentResolver resolver, MediaTarget target) {
        if (target == null) return;
        if (target.out != null) {
            try {
                target.out.close();
            } catch (IOException ignored) {}
            target.out = null;
        }
        if (target.uri != null) {
            try {
                resolver.delete(target.uri, null, null);
            } catch (Exception ignored) {}
        }
        if (target.legacyFile != null && target.legacyFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.legacyFile.delete();
        }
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
            try {
                image.close();
            } catch (Exception ignored) {}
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
                    String timestamp = filenameDateFormat.format(new Date());
                    String filename = "AstroCam_" + timestamp + ".jpg";

                    ContentResolver resolver = context.getContentResolver();
                    MediaTarget target = null;
                    BufferedOutputStream bos = null;
                    boolean success = false;
                    long writtenBytes = 0;

                    try {
                        target = openMediaTarget(resolver, filename, "image/jpeg", orientation);
                        if (target.out != null) {
                            bos = new BufferedOutputStream(target.out, 65536);
                            bos.write(bytes);
                            bos.flush();
                            writtenBytes = bytes.length;
                            success = true;
                        }

                        if (success && target.uri != null) {
                            publishMediaTarget(resolver, target);
                        } else {
                            cleanupFailedMediaTarget(resolver, target);
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "Error saving JPEG image", e);
                        cleanupFailedMediaTarget(resolver, target);
                        postError(listener, "Failed to save JPEG: " + e.getMessage(), e);
                        return;
                    } finally {
                        if (bos != null) {
                            try {
                                bos.close();
                            } catch (IOException ignored) {}
                        } else if (target != null && target.out != null) {
                            try {
                                target.out.close();
                            } catch (IOException ignored) {}
                        }
                    }

                    if (success && target.uri != null) {
                        final Uri finalUri = target.uri;
                        final long finalBytes = writtenBytes;
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (listener != null) {
                                    listener.onPhotoSaved(finalUri, filename, false, finalBytes);
                                }
                            }
                        });
                    } else {
                        postError(listener, "Failed to write JPEG file to storage.", null);
                    }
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
                    String timestamp = filenameDateFormat.format(new Date());
                    String filename = "AstroCam_" + timestamp + ".dng";

                    ContentResolver resolver = context.getContentResolver();
                    MediaTarget target = null;
                    BufferedOutputStream bos = null;
                    DngCreator dngCreator = null;
                    boolean success = false;

                    try {
                        int exifOrientation;
                        switch (orientation) {
                            case 90:
                                exifOrientation = ExifInterface.ORIENTATION_ROTATE_90;
                                break;
                            case 180:
                                exifOrientation = ExifInterface.ORIENTATION_ROTATE_180;
                                break;
                            case 270:
                                exifOrientation = ExifInterface.ORIENTATION_ROTATE_270;
                                break;
                            default:
                                exifOrientation = ExifInterface.ORIENTATION_NORMAL;
                                break;
                        }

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

                        target = openMediaTarget(resolver, filename, "image/x-adobe-dng", -1);
                        if (target.out != null) {
                            bos = new BufferedOutputStream(target.out, 65536);
                            dngCreator.writeImage(bos, rawImage);
                            bos.flush();
                            success = true;
                        }

                        if (success && target.uri != null) {
                            publishMediaTarget(resolver, target);
                        } else {
                            cleanupFailedMediaTarget(resolver, target);
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "Error saving RAW DNG image", e);
                        cleanupFailedMediaTarget(resolver, target);
                        postError(listener, "Failed to save RAW (DNG): " + e.getMessage(), e);
                        return;
                    } finally {
                        if (dngCreator != null) {
                            try {
                                dngCreator.close();
                            } catch (Exception ignored) {}
                        }
                        if (bos != null) {
                            try {
                                bos.close();
                            } catch (IOException ignored) {}
                        } else if (target != null && target.out != null) {
                            try {
                                target.out.close();
                            } catch (IOException ignored) {}
                        }
                        if (thumbnail != null && !thumbnail.isRecycled()) {
                            thumbnail.recycle();
                        }
                        try {
                            rawImage.close();
                        } catch (Exception ignored) {}
                    }

                    if (success && target.uri != null) {
                        final Uri finalUri = target.uri;
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (listener != null) {
                                    listener.onPhotoSaved(finalUri, filename, true, 0);
                                }
                            }
                        });
                    } else {
                        postError(listener, "Failed to write RAW DNG to storage.", null);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            if (thumbnail != null && !thumbnail.isRecycled()) {
                thumbnail.recycle();
            }
            try {
                rawImage.close();
            } catch (Exception ignored) {}
            postError(listener, "Photo saver executor is shutting down.", e);
        }
    }

    private void postError(final OnSaveListener listener, final String msg, final Throwable t) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onError(msg, t);
                }
            }
        });
    }

    public void release() {
        diskExecutor.shutdown();
    }
}
