package com.astrocam;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.UriPermission;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.MediaStore;
import android.system.Os;
import android.system.StructStatVfs;

import androidx.documentfile.provider.DocumentFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/**
 * Android implementation of {@link SaveDestinationGateway} supporting both
 * Storage Access Framework (SAF) external trees and default DCIM/AstroCam MediaStore storage.
 */
public class AndroidSaveDestinationGateway implements SaveDestinationGateway {

    private static final String FOLDER_NAME = "DCIM/AstroCam";

    private final Context context;

    private static final class MediaTarget {
        Uri uri;
        OutputStream out;
        File legacyFile;
        ContentValues values;
    }

    public AndroidSaveDestinationGateway(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public boolean isExternalAvailable(String treeUri) {
        if (treeUri == null || treeUri.isEmpty()) {
            return false;
        }
        try {
            Uri uri = Uri.parse(treeUri);
            ContentResolver resolver = context.getContentResolver();
            List<UriPermission> perms = resolver.getPersistedUriPermissions();
            boolean hasWriteGrant = false;
            if (perms != null) {
                for (UriPermission perm : perms) {
                    if (perm != null && uri.equals(perm.getUri()) && perm.isWritePermission()) {
                        hasWriteGrant = true;
                        break;
                    }
                }
            }
            if (!hasWriteGrant) {
                return false;
            }
            DocumentFile dir = DocumentFile.fromTreeUri(context, uri);
            return dir != null && dir.exists() && dir.isDirectory() && dir.canWrite();
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public boolean hasSufficientExternalSpace(String treeUri, long requiredBytes) {
        if (treeUri == null || treeUri.isEmpty() || requiredBytes <= 0) {
            return true;
        }
        try {
            Uri uri = Uri.parse(treeUri);
            DocumentFile dir = DocumentFile.fromTreeUri(context, uri);
            if (dir == null) {
                return true;
            }
            try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(dir.getUri(), "r")) {
                if (pfd == null) {
                    return true;
                }
                StructStatVfs stat = Os.fstatvfs(pfd.getFileDescriptor());
                long blockSize = (stat.f_frsize > 0) ? stat.f_frsize : stat.f_bsize;
                if (blockSize <= 0) {
                    return true;
                }
                long availBlocks = stat.f_bavail;
                if (availBlocks > Long.MAX_VALUE / blockSize) {
                    return true;
                }
                return (availBlocks * blockSize) >= requiredBytes;
            }
        } catch (Exception e) {
            // Provider may disallow directory FDs or fstatvfs; let write attempt proceed
            return true;
        }
    }

    @Override
    public boolean hasSufficientInternalSpace(long requiredBytes) {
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
            return availableBytes >= requiredBytes;
        } catch (Exception e) {
            // If StatFs cannot be queried on some OEM storage layout, let MediaStore decide
            return true;
        }
    }

    @Override
    public OutputTarget openExternalTarget(String treeUri, String filename, String mimeType) throws IOException {
        if (treeUri == null || treeUri.isEmpty()) {
            throw new IOException("External tree URI is empty.");
        }
        DocumentFile doc = null;
        try {
            Uri uri = Uri.parse(treeUri);
            DocumentFile dir = DocumentFile.fromTreeUri(context, uri);
            if (dir == null || !dir.exists() || !dir.isDirectory() || !dir.canWrite()) {
                throw new IOException("External directory is unavailable or not writable.");
            }

            doc = dir.createFile(mimeType, filename);
            if (doc == null && "image/x-adobe-dng".equals(mimeType)) {
                doc = dir.createFile("application/octet-stream", filename);
            }
            if (doc == null) {
                throw new IOException("Failed to create external document: " + filename);
            }

            String docName = doc.getName();
            String actualFilename = (docName != null && !docName.isEmpty()) ? docName : filename;

            OutputStream stream = openSafOutputStream(context.getContentResolver(), doc.getUri());
            if (stream == null) {
                deleteQuietly(doc);
                throw new IOException("ContentResolver returned null stream for: " + doc.getUri());
            }

            return new OutputTarget(stream, doc.getUri(), doc.getUri().toString(), actualFilename, true, doc);
        } catch (IOException e) {
            deleteQuietly(doc);
            throw e;
        } catch (Exception e) {
            deleteQuietly(doc);
            throw new IOException("Failed to open external storage target: " + e.getMessage(), e);
        }
    }

    private OutputStream openSafOutputStream(ContentResolver resolver, Uri docUri) throws IOException {
        try {
            OutputStream os = resolver.openOutputStream(docUri, "w");
            if (os != null) {
                return os;
            }
        } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
            // Fall through to alternative modes
        }
        try {
            OutputStream os = resolver.openOutputStream(docUri, "wt");
            if (os != null) {
                return os;
            }
        } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
            // Fall through to default mode
        }
        return resolver.openOutputStream(docUri);
    }

    @Override
    public OutputTarget openInternalTarget(String filename, String mimeType, int orientation) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        MediaTarget target = new MediaTarget();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
        values.put(MediaStore.Images.Media.MIME_TYPE, mimeType);
        if (orientation >= 0) {
            values.put(MediaStore.Images.Media.ORIENTATION, orientation);
        }
        target.values = values;

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER_NAME);
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                target.uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (target.uri == null) {
                    throw new IOException("MediaStore insert returned null.");
                }
                target.out = resolver.openOutputStream(target.uri);
                if (target.out == null) {
                    cleanupFailedMediaTarget(resolver, target);
                    throw new IOException("MediaStore openOutputStream returned null.");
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
                if (target.uri == null) {
                    cleanupFailedMediaTarget(resolver, target);
                    throw new IOException("MediaStore insert returned null.");
                }
            }
            return new OutputTarget(target.out, target.uri, target.uri.toString(), filename, false, target);
        } catch (IOException e) {
            cleanupFailedMediaTarget(resolver, target);
            throw e;
        } catch (Exception e) {
            cleanupFailedMediaTarget(resolver, target);
            throw new IOException("Failed to open internal MediaStore target: " + e.getMessage(), e);
        }
    }

    @Override
    public void commitTarget(OutputTarget target) throws IOException {
        if (target == null) {
            return;
        }
        if (!target.external && target.platformHandle instanceof MediaTarget) {
            MediaTarget mediaTarget = (MediaTarget) target.platformHandle;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaTarget.uri != null) {
                mediaTarget.values.clear();
                mediaTarget.values.put(MediaStore.Images.Media.IS_PENDING, 0);
                context.getContentResolver().update(mediaTarget.uri, mediaTarget.values, null, null);
            }
        }
    }

    @Override
    public void abortTarget(OutputTarget target) {
        if (target == null) {
            return;
        }
        if (target.stream != null) {
            try {
                target.stream.close();
            } catch (Exception ignored) {}
        }
        if (target.external) {
            if (target.platformHandle instanceof DocumentFile) {
                deleteQuietly((DocumentFile) target.platformHandle);
            }
        } else if (target.platformHandle instanceof MediaTarget) {
            cleanupFailedMediaTarget(context.getContentResolver(), (MediaTarget) target.platformHandle);
        }
    }

    private void deleteQuietly(DocumentFile doc) {
        if (doc != null) {
            try {
                doc.delete();
            } catch (Exception ignored) {}
        }
    }

    private void cleanupFailedMediaTarget(ContentResolver resolver, MediaTarget target) {
        if (target == null) {
            return;
        }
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
            target.uri = null;
        }
        if (target.legacyFile != null && target.legacyFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.legacyFile.delete();
        }
    }
}
