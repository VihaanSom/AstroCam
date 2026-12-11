package com.astrocam;

import android.net.Uri;

import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM black-box and behavioral tests for {@link PhotoSaver}, {@link StorageLocationStore},
 * and {@link SaveDestinationGateway} covering default internal storage, SD card / USB OTG
 * external saves, pre-write and mid-write fallbacks, storage space checks, temporary disconnect
 * preference retention, and reset-to-default behavior.
 */
public class PhotoSaverStorageTest {

    private static final long MB = 1024L * 1024L;
    private static final long MIN_FREE_JPEG = 20L * MB;
    private static final long MIN_FREE_RAW = 100L * MB;

    private static final String SD_TREE_URI =
            "content://com.android.externalstorage.documents/tree/1234-5678%3ADCIM%2FAstroCam";
    private static final String USB_OTG_TREE_URI =
            "content://com.android.externalstorage.documents/tree/USB-OTG-99%3AAstrophotography";

    private InMemoryStorageLocationStore store;
    private FakeSaveDestinationGateway gateway;
    private DirectExecutorService diskExecutor;
    private Executor callbackExecutor;
    private PhotoSaver photoSaver;
    private RecordingSaveListener saveListener;
    private RecordingFallbackListener fallbackListener;

    @Before
    public void setUp() {
        store = new InMemoryStorageLocationStore();
        gateway = new FakeSaveDestinationGateway();
        diskExecutor = new DirectExecutorService();
        callbackExecutor = new Executor() {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
        photoSaver = new PhotoSaver(gateway, store, diskExecutor, callbackExecutor);
        saveListener = new RecordingSaveListener();
        fallbackListener = new RecordingFallbackListener();
        photoSaver.setFallbackListener(fallbackListener);
    }

    // -------------------------------------------------------------------------
    // 1. Default Internal Storage Saves (treeUri == null)
    // -------------------------------------------------------------------------

    @Test
    public void saveJpeg_whenNoExternalConfigured_savesToDefaultInternalStorage() {
        byte[] payload = sampleBytes(4096, 0x2A);

        photoSaver.saveJpegBytes(payload, 90, saveListener);

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        assertEquals(0, fallbackListener.events.size());
        assertEquals(0, gateway.externalOpenAttempts);
        assertEquals(1, gateway.internalOpenAttempts);
        assertEquals(0, gateway.externalCommittedFiles.size());
        assertEquals(1, gateway.internalCommittedFiles.size());

        SavedEvent event = saveListener.savedEvents.get(0);
        assertFalse(event.isRaw);
        assertTrue(event.filename.startsWith("AstroCam_"));
        assertTrue(event.filename.endsWith(".jpg"));
        assertEquals(payload.length, event.sizeBytes);

        FakeFileRecord record = gateway.internalCommittedFiles.get(event.filename);
        assertNotNull(record);
        assertEquals("image/jpeg", record.mimeType);
        assertEquals(90, record.orientation);
        assertArrayEquals(payload, record.bytes);
    }

    @Test
    public void saveRawStream_whenNoExternalConfigured_savesToDefaultInternalStorage() {
        byte[] rawPayload = sampleBytes(128 * 1024, 0x55);

        photoSaver.saveWithFallback(
                "AstroCam_20261211_210000_001.dng",
                "image/x-adobe-dng",
                -1,
                true,
                chunkedWriter(rawPayload, 16384),
                saveListener
        );

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        assertEquals(0, fallbackListener.events.size());
        assertEquals(0, gateway.externalOpenAttempts);
        assertEquals(1, gateway.internalCommittedFiles.size());

        SavedEvent event = saveListener.savedEvents.get(0);
        assertTrue(event.isRaw);
        assertEquals("AstroCam_20261211_210000_001.dng", event.filename);
        assertEquals(rawPayload.length, event.sizeBytes);

        FakeFileRecord record = gateway.internalCommittedFiles.get(event.filename);
        assertNotNull(record);
        assertEquals("image/x-adobe-dng", record.mimeType);
        assertEquals(-1, record.orientation);
        assertArrayEquals(rawPayload, record.bytes);
    }

    // -------------------------------------------------------------------------
    // 2. External SD Card & USB OTG Saves (JPEG & RAW DNG)
    // -------------------------------------------------------------------------

    @Test
    public void saveJpeg_toSdCard_writesToExternalAndDoesNotFallback() {
        store.setLocation(SD_TREE_URI, "SD Card / AstroCam");
        gateway.externalAvailable = true;
        byte[] payload = sampleBytes(16384, 0x11);

        photoSaver.saveJpegBytes(payload, 180, saveListener);

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        assertEquals(0, fallbackListener.events.size());
        assertEquals(1, gateway.externalOpenAttempts);
        assertEquals(0, gateway.internalOpenAttempts);
        assertEquals(1, gateway.externalCommittedFiles.size());
        assertEquals(0, gateway.internalCommittedFiles.size());

        SavedEvent event = saveListener.savedEvents.get(0);
        assertFalse(event.isRaw);
        assertEquals(payload.length, event.sizeBytes);

        FakeFileRecord extRecord = gateway.externalCommittedFiles.get(event.filename);
        assertNotNull(extRecord);
        assertEquals(SD_TREE_URI, extRecord.treeUri);
        assertEquals("image/jpeg", extRecord.mimeType);
        assertArrayEquals(payload, extRecord.bytes);
    }

    @Test
    public void saveRawStream_toUsbOtg_writesToExternalAndDoesNotFallback() {
        store.setLocation(USB_OTG_TREE_URI, "USB Drive / Astrophotography");
        gateway.externalAvailable = true;
        byte[] rawPayload = sampleBytes(256 * 1024, 0x7E);

        photoSaver.saveWithFallback(
                "AstroCam_20261211_210500_123.dng",
                "image/x-adobe-dng",
                -1,
                true,
                chunkedWriter(rawPayload, 32768),
                saveListener
        );

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        assertEquals(0, fallbackListener.events.size());
        assertEquals(1, gateway.externalCommittedFiles.size());
        assertEquals(0, gateway.internalCommittedFiles.size());

        SavedEvent event = saveListener.savedEvents.get(0);
        assertTrue(event.isRaw);
        assertEquals("AstroCam_20261211_210500_123.dng", event.filename);
        assertEquals(rawPayload.length, event.sizeBytes);

        FakeFileRecord extRecord = gateway.externalCommittedFiles.get(event.filename);
        assertNotNull(extRecord);
        assertEquals(USB_OTG_TREE_URI, extRecord.treeUri);
        assertEquals("image/x-adobe-dng", extRecord.mimeType);
        assertArrayEquals(rawPayload, extRecord.bytes);
    }

    @Test
    public void saveToExternal_propagatesProviderAssignedActualFilename() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        gateway.externalActualFilenameOverride = "AstroCam_20261211_211000_000 (1).jpg";
        byte[] payload = "jpeg-data".getBytes(StandardCharsets.UTF_8);

        photoSaver.saveJpegBytes(payload, 0, saveListener);

        assertEquals(1, saveListener.savedEvents.size());
        SavedEvent event = saveListener.savedEvents.get(0);
        assertEquals("AstroCam_20261211_211000_000 (1).jpg", event.filename);
        assertEquals(payload.length, event.sizeBytes);
        assertTrue(gateway.externalCommittedFiles.containsKey("AstroCam_20261211_211000_000 (1).jpg"));
    }

    @Test
    public void saveToExternal_whenActualFilenameEmpty_fallsBackToRequestedFilename() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        gateway.externalActualFilenameOverride = "";
        byte[] payload = "raw-dng-data".getBytes(StandardCharsets.UTF_8);

        photoSaver.saveWithFallback(
                "AstroCam_20261211_211111_222.dng",
                "image/x-adobe-dng",
                -1,
                true,
                chunkedWriter(payload, 4),
                saveListener
        );

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals("AstroCam_20261211_211111_222.dng", saveListener.savedEvents.get(0).filename);
    }

    // -------------------------------------------------------------------------
    // 3. Pre-Write Unavailability Fallback
    // -------------------------------------------------------------------------

    @Test
    public void saveJpeg_whenExternalDisconnected_fallsBackToInternalAndNotifiesListener() {
        store.setLocation(USB_OTG_TREE_URI, "USB Drive");
        gateway.externalAvailable = false;
        byte[] payload = sampleBytes(8192, 0x3C);

        photoSaver.saveJpegBytes(payload, 270, saveListener);

        assertEquals(0, gateway.externalOpenAttempts);
        assertEquals(1, gateway.internalOpenAttempts);
        assertEquals(0, gateway.externalCommittedFiles.size());
        assertEquals(1, gateway.internalCommittedFiles.size());

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        SavedEvent saved = saveListener.savedEvents.get(0);
        assertFalse(saved.isRaw);
        assertEquals(payload.length, saved.sizeBytes);
        assertArrayEquals(payload, gateway.internalCommittedFiles.get(saved.filename).bytes);

        assertEquals(1, fallbackListener.events.size());
        FallbackEvent fb = fallbackListener.events.get(0);
        assertEquals(saved.filename, fb.filename);
        assertFalse(fb.isRaw);
        assertNotNull(fb.reason);
        assertFalse(fb.reason.isEmpty());

        // Preference must remain preserved across temporary disconnect
        assertEquals(USB_OTG_TREE_URI, store.getTreeUri());
        assertEquals("USB Drive", store.getDisplayName());
    }

    @Test
    public void save_whenOpenExternalTargetFailsWithExceptionsOrNull_fallsBackCleanlyToInternal() {
        List<RuntimeExceptionOrIo> failures = Arrays.asList(
                RuntimeExceptionOrIo.io(new IOException("USB drive ejected before open")),
                RuntimeExceptionOrIo.runtime(new SecurityException("Persisted URI permission revoked")),
                RuntimeExceptionOrIo.runtime(new IllegalStateException("DocumentProvider crashed")),
                RuntimeExceptionOrIo.nullTarget()
        );

        for (int i = 0; i < failures.size(); i++) {
            setUp();
            store.setLocation(SD_TREE_URI, "SD Card");
            gateway.externalAvailable = true;
            RuntimeExceptionOrIo failure = failures.get(i);
            gateway.externalOpenIoException = failure.ioException;
            gateway.externalOpenRuntimeException = failure.runtimeException;
            gateway.returnNullExternalTarget = failure.returnNull;

            byte[] payload = sampleBytes(2048 + i, 0x40 + i);
            boolean isRaw = (i % 2 == 1);
            String reqName = "AstroCam_test_" + i + (isRaw ? ".dng" : ".jpg");
            String mime = isRaw ? "image/x-adobe-dng" : "image/jpeg";

            photoSaver.saveWithFallback(reqName, mime, 0, isRaw, chunkedWriter(payload, 512), saveListener);

            assertEquals("Case " + i + " should save once", 1, saveListener.savedEvents.size());
            assertEquals("Case " + i + " should have no errors", 0, saveListener.errorEvents.size());
            assertEquals("Case " + i + " should notify fallback", 1, fallbackListener.events.size());
            assertEquals("Case " + i + " should write to internal", 1, gateway.internalCommittedFiles.size());
            assertEquals("Case " + i + " should not commit external", 0, gateway.externalCommittedFiles.size());

            FakeFileRecord intRecord = gateway.internalCommittedFiles.get(reqName);
            assertNotNull(intRecord);
            assertArrayEquals(payload, intRecord.bytes);
            assertEquals(SD_TREE_URI, store.getTreeUri());
        }
    }

    // -------------------------------------------------------------------------
    // 4. Mid-Write Disconnect / Failure Fallback & Partial Cleanup
    // -------------------------------------------------------------------------

    @Test
    public void saveJpeg_whenExternalFailsMidWrite_abortsPartialExternalAndRetriesInternal() {
        store.setLocation(USB_OTG_TREE_URI, "USB Drive");
        gateway.externalAvailable = true;
        // Larger than BufferedOutputStream's 64 KB buffer so failure occurs mid-stream write
        byte[] payload = sampleBytes(150 * 1024, 0x6B);
        gateway.externalFailAfterBytes = 70 * 1024;

        photoSaver.saveJpegBytes(payload, 90, saveListener);

        assertEquals(1, gateway.externalAbortedTargets.size());
        assertEquals(0, gateway.externalCommittedFiles.size());
        assertEquals(1, gateway.internalCommittedFiles.size());

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        SavedEvent saved = saveListener.savedEvents.get(0);
        assertEquals(payload.length, saved.sizeBytes);
        assertArrayEquals(payload, gateway.internalCommittedFiles.get(saved.filename).bytes);

        assertEquals(1, fallbackListener.events.size());
        assertEquals(saved.filename, fallbackListener.events.get(0).filename);
        assertFalse(fallbackListener.events.get(0).isRaw);
    }

    @Test
    public void saveRawStream_whenExternalFailsMidWriteOrOnClose_abortsExternalAndWritesCompletePayloadInternally() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        byte[] rawPayload = sampleBytes(180 * 1024, 0x7C);
        // Fail on the 2nd chunk write (mid-stream)
        gateway.externalFailAfterBytes = 64 * 1024;

        final AtomicInteger writerInvocations = new AtomicInteger(0);
        photoSaver.saveWithFallback(
                "AstroCam_20261211_212000_555.dng",
                "image/x-adobe-dng",
                -1,
                true,
                new PhotoSaver.StreamWriter() {
                    @Override
                    public void write(OutputStream out) throws IOException {
                        writerInvocations.incrementAndGet();
                        chunkedWriter(rawPayload, 32 * 1024).write(out);
                    }
                },
                saveListener
        );

        assertEquals("Writer must be invoked once for external and retried once for internal",
                2, writerInvocations.get());
        assertEquals(1, gateway.externalAbortedTargets.size());
        assertEquals(0, gateway.externalCommittedFiles.size());
        assertEquals(1, gateway.internalCommittedFiles.size());

        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        SavedEvent saved = saveListener.savedEvents.get(0);
        assertTrue(saved.isRaw);
        assertEquals(rawPayload.length, saved.sizeBytes);
        assertArrayEquals(rawPayload, gateway.internalCommittedFiles.get(saved.filename).bytes);

        assertEquals(1, fallbackListener.events.size());
        assertTrue(fallbackListener.events.get(0).isRaw);
    }

    @Test
    public void saveSmallPayload_whenExternalStreamCloseThrowsIoException_abortsExternalAndFallsBackToInternal() {
        store.setLocation(USB_OTG_TREE_URI, "USB Drive");
        gateway.externalAvailable = true;
        gateway.externalFailOnClose = true;
        byte[] payload = sampleBytes(1024, 0x19);

        photoSaver.saveJpegBytes(payload, 0, saveListener);

        assertEquals(1, gateway.externalAbortedTargets.size());
        assertEquals(0, gateway.externalCommittedFiles.size());
        assertEquals(1, gateway.internalCommittedFiles.size());
        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        assertEquals(1, fallbackListener.events.size());
        assertArrayEquals(payload, gateway.internalCommittedFiles.get(saveListener.savedEvents.get(0).filename).bytes);
    }

    @Test
    public void save_whenExternalCommitThrowsIoException_abortsExternalAndFallsBackToInternal() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        gateway.externalCommitException = new IOException("Drive disconnected during commit");
        byte[] payload = sampleBytes(4096, 0x22);

        photoSaver.saveJpegBytes(payload, 0, saveListener);

        assertEquals(1, gateway.externalAbortedTargets.size());
        assertEquals(0, gateway.externalCommittedFiles.size());
        assertEquals(1, gateway.internalCommittedFiles.size());
        assertEquals(1, saveListener.savedEvents.size());
        assertEquals(1, fallbackListener.events.size());
        assertTrue(fallbackListener.events.get(0).reason.contains("Drive disconnected during commit"));
    }

    // -------------------------------------------------------------------------
    // 5. hasSufficientStorage(boolean isRaw)
    // -------------------------------------------------------------------------

    @Test
    public void hasSufficientStorage_whenNoExternalConfigured_checksInternalThresholdsOnly() {
        gateway.internalFreeBytes = 50L * MB; // >= 20 MB (JPEG), < 100 MB (RAW)
        gateway.externalFreeBytes = 500L * MB;

        assertTrue(photoSaver.hasSufficientStorage(false));
        assertEquals(Long.valueOf(MIN_FREE_JPEG), gateway.lastInternalRequiredBytes);
        assertFalse(photoSaver.hasSufficientStorage(true));
        assertEquals(Long.valueOf(MIN_FREE_RAW), gateway.lastInternalRequiredBytes);
        assertEquals(0, gateway.externalSpaceChecks);
        assertEquals(2, gateway.internalSpaceChecks);
    }

    @Test
    public void hasSufficientStorage_whenExternalConfiguredAndAvailable_checksExternalSpace() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        gateway.externalFreeBytes = 150L * MB;
        gateway.internalFreeBytes = 5L * MB; // internal is low, external has plenty

        assertTrue(photoSaver.hasSufficientStorage(false));
        assertTrue(photoSaver.hasSufficientStorage(true));
        assertEquals(2, gateway.externalSpaceChecks);
        assertEquals(0, gateway.internalSpaceChecks);

        // Now drop external below RAW threshold (100 MB) while keeping above JPEG threshold (20 MB)
        gateway.externalFreeBytes = 60L * MB;
        assertTrue(photoSaver.hasSufficientStorage(false));
        assertFalse(photoSaver.hasSufficientStorage(true));
    }

    @Test
    public void hasSufficientStorage_whenExternalDisconnected_fallsBackToInternalSpaceCheck() {
        store.setLocation(USB_OTG_TREE_URI, "USB Drive");
        gateway.externalAvailable = false;
        gateway.externalFreeBytes = 0L; // would block if checked
        gateway.internalFreeBytes = 200L * MB;

        assertTrue(photoSaver.hasSufficientStorage(false));
        assertTrue(photoSaver.hasSufficientStorage(true));
        assertEquals(0, gateway.externalSpaceChecks);
        assertEquals(2, gateway.internalSpaceChecks);

        // And when internal is genuinely too low for RAW (100 MB), it still returns false
        gateway.internalFreeBytes = 50L * MB;
        assertTrue(photoSaver.hasSufficientStorage(false));
        assertFalse(photoSaver.hasSufficientStorage(true));
    }

    // -------------------------------------------------------------------------
    // 6. Temporary Disconnect Preserves Preference & Reconnect Resumes External
    // -------------------------------------------------------------------------

    @Test
    public void temporaryDisconnect_preservesPreferenceAndReconnectResumesExternalSaves() {
        store.setLocation(USB_OTG_TREE_URI, "USB Astrophotography");

        // Capture 1: connected -> saves to USB OTG
        gateway.externalAvailable = true;
        byte[] firstPayload = "capture-1".getBytes(StandardCharsets.UTF_8);
        photoSaver.saveJpegBytes(firstPayload, 0, saveListener);

        // Capture 2: disconnected -> checks internal space, saves to internal, notifies fallback, keeps pref
        gateway.externalAvailable = false;
        gateway.internalFreeBytes = 300L * MB;
        assertTrue(photoSaver.hasSufficientStorage(true));
        byte[] secondPayload = "capture-2".getBytes(StandardCharsets.UTF_8);
        photoSaver.saveJpegBytes(secondPayload, 0, saveListener);

        assertEquals(USB_OTG_TREE_URI, store.getTreeUri());
        assertEquals("USB Astrophotography", store.getDisplayName());
        assertTrue(photoSaver.isExternalLocationConfigured());
        assertFalse(photoSaver.isExternalLocationAvailable());

        // Capture 3: reconnected -> resumes saving to USB OTG with no new fallback
        gateway.externalAvailable = true;
        assertTrue(photoSaver.isExternalLocationAvailable());
        byte[] thirdPayload = "capture-3".getBytes(StandardCharsets.UTF_8);
        photoSaver.saveJpegBytes(thirdPayload, 0, saveListener);

        assertEquals(3, saveListener.savedEvents.size());
        assertEquals(0, saveListener.errorEvents.size());
        assertEquals(1, fallbackListener.events.size());
        assertEquals(2, gateway.externalCommittedHistory.size());
        assertEquals(1, gateway.internalCommittedHistory.size());
        assertArrayEquals(firstPayload, gateway.externalCommittedHistory.get(0).bytes);
        assertArrayEquals(secondPayload, gateway.internalCommittedHistory.get(0).bytes);
        assertArrayEquals(thirdPayload, gateway.externalCommittedHistory.get(1).bytes);
    }

    // -------------------------------------------------------------------------
    // 7. Resetting to Default (store.clear())
    // -------------------------------------------------------------------------

    @Test
    public void clearLocation_routesSubsequentSavesDirectlyToInternalWithNoFallback() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        photoSaver.saveJpegBytes("on-sd".getBytes(StandardCharsets.UTF_8), 0, saveListener);

        store.clear();

        assertNull(store.getTreeUri());
        assertNull(store.getDisplayName());
        assertFalse(photoSaver.isExternalLocationConfigured());
        assertFalse(photoSaver.isExternalLocationAvailable());

        int extAttemptsBefore = gateway.externalOpenAttempts;
        photoSaver.saveJpegBytes("after-reset".getBytes(StandardCharsets.UTF_8), 0, saveListener);

        assertEquals(extAttemptsBefore, gateway.externalOpenAttempts);
        assertEquals(1, gateway.externalCommittedFiles.size());
        assertEquals(1, gateway.internalCommittedFiles.size());
        assertEquals(0, fallbackListener.events.size());
        assertEquals(2, saveListener.savedEvents.size());
    }

    // -------------------------------------------------------------------------
    // 8. Status Helpers, Store Edge Cases & Error Reporting
    // -------------------------------------------------------------------------

    @Test
    public void statusHelpers_reflectConfigurationAndAvailabilityAccurately() {
        assertSame(store, photoSaver.getStorageLocationStore());
        assertFalse(photoSaver.isExternalLocationConfigured());
        assertFalse(photoSaver.isExternalLocationAvailable());

        store.setLocation("", "Ignored");
        assertNull(store.getTreeUri());
        assertNull(store.getDisplayName());
        assertFalse(photoSaver.isExternalLocationConfigured());

        store.setLocation(SD_TREE_URI, null);
        assertTrue(photoSaver.isExternalLocationConfigured());
        assertNull(store.getDisplayName());

        gateway.externalAvailable = false;
        assertFalse(photoSaver.isExternalLocationAvailable());

        gateway.externalAvailable = true;
        assertTrue(photoSaver.isExternalLocationAvailable());
    }

    @Test
    public void doubleFailure_whenExternalAndInternalBothFail_invokesOnErrorAndNotOnPhotoSaved() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        gateway.externalOpenIoException = new IOException("SD card removed");
        gateway.internalOpenIoException = new IOException("Internal storage full");

        photoSaver.saveJpegBytes("lost-frame".getBytes(StandardCharsets.UTF_8), 0, saveListener);

        assertEquals(0, saveListener.savedEvents.size());
        assertEquals(1, saveListener.errorEvents.size());
        assertEquals(0, fallbackListener.events.size());
        assertTrue(saveListener.errorEvents.get(0).message.contains("Internal storage full"));
    }

    @Test
    public void doubleFailure_whenInternalFailsMidWrite_abortsInternalAndInvokesOnError() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = false;
        gateway.internalFailAfterBytes = 10;

        photoSaver.saveJpegBytes(sampleBytes(128 * 1024, 0x05), 0, saveListener);

        assertEquals(0, saveListener.savedEvents.size());
        assertEquals(1, saveListener.errorEvents.size());
        assertEquals(0, fallbackListener.events.size());
        assertEquals(1, gateway.internalAbortedTargets.size());
        assertEquals(0, gateway.internalCommittedFiles.size());
    }

    @Test
    public void saveJpegBytes_withNullBytes_invokesOnErrorWithoutTouchingGateway() {
        photoSaver.saveJpegBytes(null, 0, saveListener);

        assertEquals(0, saveListener.savedEvents.size());
        assertEquals(1, saveListener.errorEvents.size());
        assertEquals(0, gateway.externalOpenAttempts);
        assertEquals(0, gateway.internalOpenAttempts);
    }

    @Test
    public void saveJpegBytes_afterRelease_invokesOnErrorViaExecutorRejection() {
        photoSaver.release();

        photoSaver.saveJpegBytes("frame".getBytes(StandardCharsets.UTF_8), 0, saveListener);

        assertEquals(0, saveListener.savedEvents.size());
        assertEquals(1, saveListener.errorEvents.size());
        assertTrue(saveListener.errorEvents.get(0).throwable instanceof RejectedExecutionException);
    }

    // -------------------------------------------------------------------------
    // Test Helpers & Fakes
    // -------------------------------------------------------------------------

    private static byte[] sampleBytes(int size, int seed) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ((i * 31 + seed) & 0xFF);
        }
        return data;
    }

    private static PhotoSaver.StreamWriter chunkedWriter(final byte[] data, final int chunkSize) {
        return new PhotoSaver.StreamWriter() {
            @Override
            public void write(OutputStream out) throws IOException {
                int offset = 0;
                while (offset < data.length) {
                    int len = Math.min(chunkSize, data.length - offset);
                    out.write(data, offset, len);
                    offset += len;
                }
            }
        };
    }

    private static final class InMemoryStorageLocationStore implements StorageLocationStore {
        private String treeUri;
        private String displayName;

        @Override
        public synchronized String getTreeUri() {
            return (treeUri == null || treeUri.isEmpty()) ? null : treeUri;
        }

        @Override
        public synchronized String getDisplayName() {
            if (getTreeUri() == null) {
                return null;
            }
            return (displayName == null || displayName.isEmpty()) ? null : displayName;
        }

        @Override
        public synchronized void setLocation(String treeUri, String displayName) {
            if (treeUri == null || treeUri.isEmpty()) {
                clear();
                return;
            }
            this.treeUri = treeUri;
            this.displayName = displayName;
        }

        @Override
        public synchronized void clear() {
            this.treeUri = null;
            this.displayName = null;
        }
    }

    private static final class FakeFileRecord {
        final String treeUri;
        final String filename;
        final String mimeType;
        final int orientation;
        final byte[] bytes;

        FakeFileRecord(String treeUri, String filename, String mimeType, int orientation, byte[] bytes) {
            this.treeUri = treeUri;
            this.filename = filename;
            this.mimeType = mimeType;
            this.orientation = orientation;
            this.bytes = bytes;
        }
    }

    private static final class FakeHandle {
        final String treeUri;
        final String filename;
        final String mimeType;
        final int orientation;
        final ByteArrayOutputStream buffer;

        FakeHandle(String treeUri, String filename, String mimeType, int orientation, ByteArrayOutputStream buffer) {
            this.treeUri = treeUri;
            this.filename = filename;
            this.mimeType = mimeType;
            this.orientation = orientation;
            this.buffer = buffer;
        }
    }

    private static final class FakeSaveDestinationGateway implements SaveDestinationGateway {
        boolean externalAvailable = false;
        long externalFreeBytes = 1024L * MB;
        long internalFreeBytes = 1024L * MB;

        String externalActualFilenameOverride = null;
        IOException externalOpenIoException = null;
        RuntimeException externalOpenRuntimeException = null;
        boolean returnNullExternalTarget = false;
        long externalFailAfterBytes = -1L;
        boolean externalFailOnClose = false;
        IOException externalCommitException = null;

        IOException internalOpenIoException = null;
        long internalFailAfterBytes = -1L;

        int externalOpenAttempts = 0;
        int internalOpenAttempts = 0;
        int externalSpaceChecks = 0;
        int internalSpaceChecks = 0;
        Long lastInternalRequiredBytes = null;

        final Map<String, FakeFileRecord> externalCommittedFiles = new LinkedHashMap<>();
        final Map<String, FakeFileRecord> internalCommittedFiles = new LinkedHashMap<>();
        final List<FakeFileRecord> externalCommittedHistory = new ArrayList<>();
        final List<FakeFileRecord> internalCommittedHistory = new ArrayList<>();
        final List<OutputTarget> externalAbortedTargets = new ArrayList<>();
        final List<OutputTarget> internalAbortedTargets = new ArrayList<>();

        @Override
        public boolean isExternalAvailable(String treeUri) {
            return treeUri != null && !treeUri.isEmpty() && externalAvailable;
        }

        @Override
        public boolean hasSufficientExternalSpace(String treeUri, long requiredBytes) {
            externalSpaceChecks++;
            return externalFreeBytes >= requiredBytes;
        }

        @Override
        public boolean hasSufficientInternalSpace(long requiredBytes) {
            internalSpaceChecks++;
            lastInternalRequiredBytes = requiredBytes;
            return internalFreeBytes >= requiredBytes;
        }

        @Override
        public OutputTarget openExternalTarget(String treeUri, String filename, String mimeType) throws IOException {
            externalOpenAttempts++;
            if (externalOpenIoException != null) {
                throw externalOpenIoException;
            }
            if (externalOpenRuntimeException != null) {
                throw externalOpenRuntimeException;
            }
            if (returnNullExternalTarget) {
                return null;
            }
            String actualName = (externalActualFilenameOverride != null)
                    ? externalActualFilenameOverride
                    : filename;
            String storageKey = (actualName != null && !actualName.isEmpty()) ? actualName : filename;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            OutputStream stream = new FaultInjectingOutputStream(baos, externalFailAfterBytes, externalFailOnClose);
            FakeHandle handle = new FakeHandle(treeUri, storageKey, mimeType, -1, baos);
            return new OutputTarget(stream, null, "fake://external/" + storageKey, actualName, true, handle);
        }

        @Override
        public OutputTarget openInternalTarget(String filename, String mimeType, int orientation) throws IOException {
            internalOpenAttempts++;
            if (internalOpenIoException != null) {
                throw internalOpenIoException;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            OutputStream stream = new FaultInjectingOutputStream(baos, internalFailAfterBytes, false);
            FakeHandle handle = new FakeHandle(null, filename, mimeType, orientation, baos);
            return new OutputTarget(stream, null, "fake://internal/" + filename, filename, false, handle);
        }

        @Override
        public void commitTarget(OutputTarget target) throws IOException {
            FakeHandle handle = (FakeHandle) target.platformHandle;
            if (target.external) {
                if (externalCommitException != null) {
                    throw externalCommitException;
                }
                FakeFileRecord rec = new FakeFileRecord(
                        handle.treeUri, handle.filename, handle.mimeType, handle.orientation, handle.buffer.toByteArray());
                externalCommittedFiles.put(handle.filename, rec);
                externalCommittedHistory.add(rec);
            } else {
                FakeFileRecord rec = new FakeFileRecord(
                        null, handle.filename, handle.mimeType, handle.orientation, handle.buffer.toByteArray());
                internalCommittedFiles.put(handle.filename, rec);
                internalCommittedHistory.add(rec);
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
                } catch (IOException ignored) {}
            }
            if (target.external) {
                externalAbortedTargets.add(target);
                if (target.platformHandle instanceof FakeHandle) {
                    externalCommittedFiles.remove(((FakeHandle) target.platformHandle).filename);
                }
            } else {
                internalAbortedTargets.add(target);
                if (target.platformHandle instanceof FakeHandle) {
                    internalCommittedFiles.remove(((FakeHandle) target.platformHandle).filename);
                }
            }
        }
    }

    private static final class FaultInjectingOutputStream extends FilterOutputStream {
        private final long failAfterBytes;
        private final boolean failOnClose;
        private long written = 0L;

        FaultInjectingOutputStream(OutputStream out, long failAfterBytes, boolean failOnClose) {
            super(out);
            this.failAfterBytes = failAfterBytes;
            this.failOnClose = failOnClose;
        }

        @Override
        public void write(int b) throws IOException {
            if (failAfterBytes >= 0 && written + 1 > failAfterBytes) {
                throw new IOException("Simulated disconnect during single-byte write");
            }
            out.write(b);
            written++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (failAfterBytes >= 0 && written + len > failAfterBytes) {
                int allowed = (int) Math.max(0L, failAfterBytes - written);
                if (allowed > 0) {
                    out.write(b, off, allowed);
                    written += allowed;
                }
                throw new IOException("Simulated disconnect after " + written + " bytes");
            }
            out.write(b, off, len);
            written += len;
        }

        @Override
        public void close() throws IOException {
            if (failOnClose) {
                throw new IOException("Simulated disconnect on close");
            }
            super.close();
        }
    }

    private static final class DirectExecutorService extends AbstractExecutorService {
        private boolean shutdown = false;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return Collections.emptyList();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            if (shutdown) {
                throw new RejectedExecutionException("Executor already shut down");
            }
            command.run();
        }
    }

    private static final class SavedEvent {
        final Uri uri;
        final String filename;
        final boolean isRaw;
        final long sizeBytes;

        SavedEvent(Uri uri, String filename, boolean isRaw, long sizeBytes) {
            this.uri = uri;
            this.filename = filename;
            this.isRaw = isRaw;
            this.sizeBytes = sizeBytes;
        }
    }

    private static final class ErrorEvent {
        final String message;
        final Throwable throwable;

        ErrorEvent(String message, Throwable throwable) {
            this.message = message;
            this.throwable = throwable;
        }
    }

    private static final class FallbackEvent {
        final String filename;
        final boolean isRaw;
        final String reason;

        FallbackEvent(String filename, boolean isRaw, String reason) {
            this.filename = filename;
            this.isRaw = isRaw;
            this.reason = reason;
        }
    }

    private static final class RecordingSaveListener implements PhotoSaver.OnSaveListener {
        final List<SavedEvent> savedEvents = new ArrayList<>();
        final List<ErrorEvent> errorEvents = new ArrayList<>();

        @Override
        public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
            savedEvents.add(new SavedEvent(uri, filename, isRaw, sizeBytes));
        }

        @Override
        public void onError(String error, Throwable t) {
            errorEvents.add(new ErrorEvent(error, t));
        }
    }

    private static final class RecordingFallbackListener implements PhotoSaver.FallbackListener {
        final List<FallbackEvent> events = new ArrayList<>();

        @Override
        public void onFallbackToDefaultStorage(String filename, boolean isRaw, String reason) {
            events.add(new FallbackEvent(filename, isRaw, reason));
        }
    }

    private static final class RuntimeExceptionOrIo {
        final IOException ioException;
        final RuntimeException runtimeException;
        final boolean returnNull;

        private RuntimeExceptionOrIo(IOException ioException, RuntimeException runtimeException, boolean returnNull) {
            this.ioException = ioException;
            this.runtimeException = runtimeException;
            this.returnNull = returnNull;
        }

        static RuntimeExceptionOrIo io(IOException e) {
            return new RuntimeExceptionOrIo(e, null, false);
        }

        static RuntimeExceptionOrIo runtime(RuntimeException e) {
            return new RuntimeExceptionOrIo(null, e, false);
        }

        static RuntimeExceptionOrIo nullTarget() {
            return new RuntimeExceptionOrIo(null, null, true);
        }
    }
}
