package com.astrocam;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.net.Uri;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Gate 2 Challenger regression tests probing edge cases, concurrency, error paths,
 * CountingOutputStream offsets/empty payloads, SharedPreferencesStorageLocationStore
 * concurrency/null handling, and boundary conditions.
 */
public class PhotoSaverChallengerTest {

    private static final long MB = 1024L * 1024L;
    private static final long MIN_FREE_JPEG = 20L * MB;
    private static final long MIN_FREE_RAW = 100L * MB;

    private static final String SD_TREE_URI =
            "content://com.android.externalstorage.documents/tree/ABCD-1234%3ADCIM%2FAstroCam";

    private InMemoryStore store;
    private ChallengerGateway gateway;
    private ExecutorService diskExecutor;
    private ExecutorService callbackPool;
    private PhotoSaver photoSaver;

    @Before
    public void setUp() {
        store = new InMemoryStore();
        gateway = new ChallengerGateway();
        diskExecutor = Executors.newSingleThreadExecutor();
        callbackPool = Executors.newSingleThreadExecutor();
        photoSaver = new PhotoSaver(gateway, store, diskExecutor, callbackPool);
    }

    @After
    public void tearDown() {
        photoSaver.release();
        diskExecutor.shutdownNow();
        callbackPool.shutdownNow();
    }

    // -------------------------------------------------------------------------
    // 1. CountingOutputStream: non-zero offsets, single-byte writes, empty payload
    // -------------------------------------------------------------------------

    @Test
    public void saveWithFallback_nonZeroBufferOffsetsAndMixedWrites_countsAndWritesExactBytes() throws Exception {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;

        final byte[] backing = new byte[512];
        for (int i = 0; i < backing.length; i++) {
            backing[i] = (byte) (i & 0xFF);
        }
        // Expected slice: byte(0x7F) + backing[17..117) + backing[200..350)
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(0x7F);
        expected.write(backing, 17, 100);
        expected.write(backing, 200, 150);
        byte[] expectedBytes = expected.toByteArray();

        final CountDownLatch latch = new CountDownLatch(1);
        final List<Long> sizes = new ArrayList<>();
        final List<String> names = new ArrayList<>();

        photoSaver.saveWithFallback(
                "AstroCam_offset.jpg",
                "image/jpeg",
                0,
                false,
                new PhotoSaver.StreamWriter() {
                    @Override
                    public void write(OutputStream out) throws IOException {
                        out.write(0x7F);
                        out.write(backing, 17, 100);
                        out.write(backing, 200, 150);
                    }
                },
                new PhotoSaver.OnSaveListener() {
                    @Override
                    public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                        names.add(filename);
                        sizes.add(sizeBytes);
                        latch.countDown();
                    }

                    @Override
                    public void onError(String error, Throwable t) {
                        latch.countDown();
                    }
                }
        );

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(1, sizes.size());
        assertEquals(expectedBytes.length, sizes.get(0).longValue());
        byte[] actual = gateway.externalFiles.get(names.get(0));
        assertNotNull(actual);
        assertArrayEquals(expectedBytes, actual);
    }

    @Test
    public void saveJpegBytes_emptyPayload_savesZeroBytesCleanly() throws Exception {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicLong reportedSize = new AtomicLong(-1L);
        final List<String> errors = new ArrayList<>();

        photoSaver.saveJpegBytes(new byte[0], 0, new PhotoSaver.OnSaveListener() {
            @Override
            public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                reportedSize.set(sizeBytes);
                latch.countDown();
            }

            @Override
            public void onError(String error, Throwable t) {
                errors.add(error);
                latch.countDown();
            }
        });

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertTrue(errors.isEmpty());
        assertEquals(0L, reportedSize.get());
        assertEquals(1, gateway.externalFiles.size());
    }

    // -------------------------------------------------------------------------
    // 2. Multi-megabyte mid-write disconnect (>64KB buffer) + writer retry fidelity
    // -------------------------------------------------------------------------

    @Test
    public void saveLargeRawStream_midWriteDisconnectAfterMultipleBufferFlushes_abortsExternalAndSavesFullInternal() throws Exception {
        store.setLocation(SD_TREE_URI, "USB OTG");
        gateway.externalAvailable = true;
        gateway.externalFailAfterBytes = 250 * 1024; // fails after multiple 64KB flushes

        final byte[] largePayload = new byte[1024 * 1024]; // 1 MB
        for (int i = 0; i < largePayload.length; i++) {
            largePayload[i] = (byte) ((i * 13 + 7) & 0xFF);
        }

        final AtomicInteger attempts = new AtomicInteger(0);
        final CountDownLatch latch = new CountDownLatch(2);
        final List<Long> savedSizes = new ArrayList<>();
        final List<String> savedNames = new ArrayList<>();
        final List<String> fallbackNames = new ArrayList<>();

        photoSaver.setFallbackListener(new PhotoSaver.FallbackListener() {
            @Override
            public void onFallbackToDefaultStorage(String filename, boolean isRaw, String reason) {
                fallbackNames.add(filename);
                latch.countDown();
            }
        });

        photoSaver.saveWithFallback(
                "AstroCam_large.dng",
                "image/x-adobe-dng",
                -1,
                true,
                new PhotoSaver.StreamWriter() {
                    @Override
                    public void write(OutputStream out) throws IOException {
                        attempts.incrementAndGet();
                        int off = 0;
                        while (off < largePayload.length) {
                            int len = Math.min(4096, largePayload.length - off);
                            out.write(largePayload, off, len);
                            off += len;
                        }
                    }
                },
                new PhotoSaver.OnSaveListener() {
                    @Override
                    public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                        savedNames.add(filename);
                        savedSizes.add(sizeBytes);
                        latch.countDown();
                    }

                    @Override
                    public void onError(String error, Throwable t) {
                        latch.countDown();
                    }
                }
        );

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(2, attempts.get());
        assertEquals(1, gateway.externalAbortCount.get());
        assertEquals(0, gateway.externalFiles.size());
        assertEquals(1, gateway.internalFiles.size());
        assertEquals(1, savedSizes.size());
        assertEquals(largePayload.length, savedSizes.get(0).longValue());
        assertEquals(savedNames.get(0), fallbackNames.get(0));
        assertArrayEquals(largePayload, gateway.internalFiles.get(savedNames.get(0)));
    }

    @Test
    public void save_whenExternalCloseThrowsAndAbortCloseAlsoThrows_stillCompletesInternalFallback() throws Exception {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;
        gateway.externalFailOnClose = true;
        gateway.externalThrowRuntimeOnAbortClose = true;
        gateway.externalActualFilenameOverride = "EXT_IGNORED.jpg";
        gateway.internalActualFilenameOverride = "INT_ACTUAL.jpg";

        byte[] payload = "safe-fallback".getBytes(StandardCharsets.UTF_8);
        final CountDownLatch latch = new CountDownLatch(2);
        final List<String> savedNames = new ArrayList<>();
        final List<String> fallbackNames = new ArrayList<>();

        photoSaver.setFallbackListener(new PhotoSaver.FallbackListener() {
            @Override
            public void onFallbackToDefaultStorage(String filename, boolean isRaw, String reason) {
                fallbackNames.add(filename);
                latch.countDown();
            }
        });

        photoSaver.saveWithFallback(
                "REQ.jpg",
                "image/jpeg",
                0,
                false,
                new PhotoSaver.StreamWriter() {
                    @Override
                    public void write(OutputStream out) throws IOException {
                        out.write(payload);
                    }
                },
                new PhotoSaver.OnSaveListener() {
                    @Override
                    public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                        savedNames.add(filename);
                        latch.countDown();
                    }

                    @Override
                    public void onError(String error, Throwable t) {
                        latch.countDown();
                    }
                }
        );

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(1, gateway.externalAbortCount.get());
        assertEquals(Collections.singletonList("INT_ACTUAL.jpg"), savedNames);
        assertEquals(Collections.singletonList("INT_ACTUAL.jpg"), fallbackNames);
        assertArrayEquals(payload, gateway.internalFiles.get("INT_ACTUAL.jpg"));
    }

    // -------------------------------------------------------------------------
    // 3. Listener null & FallbackListener exception safety
    // -------------------------------------------------------------------------

    @Test
    public void saveWithNullListeners_onFallbackAndOnDoubleFailure_doesNotThrow() throws Exception {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = false;
        photoSaver.setFallbackListener(null);

        final CountDownLatch syncBarrier = new CountDownLatch(1);
        photoSaver.saveJpegBytes("no-listener".getBytes(StandardCharsets.UTF_8), 0, null);
        // Enqueue a follow-up task on the same single-threaded diskExecutor to await completion
        diskExecutor.execute(new Runnable() {
            @Override
            public void run() {
                syncBarrier.countDown();
            }
        });
        assertTrue(syncBarrier.await(5, TimeUnit.SECONDS));
        assertEquals(1, gateway.internalFiles.size());

        // Double failure with null OnSaveListener
        gateway.internalOpenIoException = new IOException("Full");
        final CountDownLatch syncBarrier2 = new CountDownLatch(1);
        photoSaver.saveJpegBytes("double-fail-null".getBytes(StandardCharsets.UTF_8), 0, null);
        diskExecutor.execute(new Runnable() {
            @Override
            public void run() {
                syncBarrier2.countDown();
            }
        });
        assertTrue(syncBarrier2.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void fallbackListenerThrowingRuntimeException_doesNotPreventOnPhotoSavedCallback() throws Exception {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = false;

        // Callback executor that catches unchecked exceptions per posted Runnable (like Handler/Looper isolation)
        Executor isolatingExecutor = new Executor() {
            @Override
            public void execute(Runnable command) {
                try {
                    command.run();
                } catch (RuntimeException ignored) {
                }
            }
        };
        PhotoSaver isolatedSaver = new PhotoSaver(gateway, store, diskExecutor, isolatingExecutor);
        isolatedSaver.setFallbackListener(new PhotoSaver.FallbackListener() {
            @Override
            public void onFallbackToDefaultStorage(String filename, boolean isRaw, String reason) {
                throw new RuntimeException("UI listener failure");
            }
        });

        final CountDownLatch latch = new CountDownLatch(1);
        final List<String> saved = new ArrayList<>();
        isolatedSaver.saveJpegBytes("resilient".getBytes(StandardCharsets.UTF_8), 0, new PhotoSaver.OnSaveListener() {
            @Override
            public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                saved.add(filename);
                latch.countDown();
            }

            @Override
            public void onError(String error, Throwable t) {
                latch.countDown();
            }
        });

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(1, saved.size());
    }

    // -------------------------------------------------------------------------
    // 4. hasSufficientStorage exact boundaries & fallback behavior
    // -------------------------------------------------------------------------

    @Test
    public void hasSufficientStorage_exactThresholds_inclusiveBoundary() {
        store.setLocation(SD_TREE_URI, "SD Card");
        gateway.externalAvailable = true;

        gateway.externalFreeBytes = MIN_FREE_JPEG;
        assertTrue(photoSaver.hasSufficientStorage(false));
        gateway.externalFreeBytes = MIN_FREE_JPEG - 1;
        assertFalse(photoSaver.hasSufficientStorage(false));

        gateway.externalFreeBytes = MIN_FREE_RAW;
        assertTrue(photoSaver.hasSufficientStorage(true));
        gateway.externalFreeBytes = MIN_FREE_RAW - 1;
        assertFalse(photoSaver.hasSufficientStorage(true));
    }

    @Test
    public void hasSufficientStorage_whenExternalSpaceCheckOptimisticTrueButDriveFullOnWrite_fallsBackToInternal() throws Exception {
        // Simulates SAF provider disallowing fstatvfs -> hasSufficientExternalSpace returns true,
        // then write fails with ENOSPC and PhotoSaver falls back to internal storage.
        store.setLocation(SD_TREE_URI, "USB Drive");
        gateway.externalAvailable = true;
        gateway.externalFreeBytes = Long.MAX_VALUE; // optimistic true
        assertTrue(photoSaver.hasSufficientStorage(false));

        gateway.externalFailAfterBytes = 128; // simulated ENOSPC during write
        byte[] payload = new byte[128 * 1024];
        final CountDownLatch latch = new CountDownLatch(2);
        final List<String> saved = new ArrayList<>();
        final List<String> fallbacks = new ArrayList<>();

        photoSaver.setFallbackListener(new PhotoSaver.FallbackListener() {
            @Override
            public void onFallbackToDefaultStorage(String filename, boolean isRaw, String reason) {
                fallbacks.add(reason);
                latch.countDown();
            }
        });

        photoSaver.saveJpegBytes(payload, 0, new PhotoSaver.OnSaveListener() {
            @Override
            public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                saved.add(filename);
                latch.countDown();
            }

            @Override
            public void onError(String error, Throwable t) {
                latch.countDown();
            }
        });

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(1, saved.size());
        assertEquals(1, fallbacks.size());
        assertEquals(1, gateway.internalFiles.size());
        assertEquals(0, gateway.externalFiles.size());
    }

    // -------------------------------------------------------------------------
    // 5. Concurrent saves + concurrent location/availability changes
    // -------------------------------------------------------------------------

    @Test
    public void concurrentSavesWithDynamicStorageChanges_allCompleteWithoutCorruption() throws Exception {
        final int totalSaves = 40;
        final CountDownLatch savedLatch = new CountDownLatch(totalSaves);
        final List<String> errors = new CopyOnWriteArrayList<>();
        final AtomicInteger savedCount = new AtomicInteger(0);

        ExecutorService callers = Executors.newFixedThreadPool(4);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < totalSaves; i++) {
            final int idx = i;
            futures.add(callers.submit(new Runnable() {
                @Override
                public void run() {
                    if (idx % 5 == 0) {
                        store.setLocation(SD_TREE_URI, "SD Card");
                        gateway.externalAvailable = (idx % 2 == 0);
                    } else if (idx % 7 == 0) {
                        store.clear();
                    }
                    final byte[] data = ("frame-" + idx).getBytes(StandardCharsets.UTF_8);
                    photoSaver.saveWithFallback(
                            "AstroCam_concurrent_" + idx + ".jpg",
                            "image/jpeg",
                            0,
                            false,
                            new PhotoSaver.StreamWriter() {
                                @Override
                                public void write(OutputStream out) throws IOException {
                                    out.write(data);
                                }
                            },
                            new PhotoSaver.OnSaveListener() {
                                @Override
                                public void onPhotoSaved(Uri uri, String filename, boolean isRaw, long sizeBytes) {
                                    assertEquals(data.length, sizeBytes);
                                    savedCount.incrementAndGet();
                                    savedLatch.countDown();
                                }

                                @Override
                                public void onError(String error, Throwable t) {
                                    errors.add(error);
                                    savedLatch.countDown();
                                }
                            }
                    );
                }
            }));
        }

        for (Future<?> f : futures) {
            f.get(5, TimeUnit.SECONDS);
        }
        callers.shutdown();
        assertTrue(savedLatch.await(10, TimeUnit.SECONDS));
        assertTrue("Unexpected errors: " + errors, errors.isEmpty());
        assertEquals(totalSaves, savedCount.get());
        assertEquals(totalSaves, gateway.externalFiles.size() + gateway.internalFiles.size());
    }

    // -------------------------------------------------------------------------
    // 6. Real SharedPreferencesStorageLocationStore concurrency & null/empty tests
    // -------------------------------------------------------------------------

    @Test
    public void sharedPreferencesStore_nullEmptyAndConcurrentAccess_isConsistentAndThreadSafe() throws Exception {
        Context proxyContext = createInMemorySharedPrefsContext();
        final StorageLocationStore.SharedPreferencesStorageLocationStore realStore =
                new StorageLocationStore.SharedPreferencesStorageLocationStore(proxyContext);

        assertNull(realStore.getTreeUri());
        assertNull(realStore.getDisplayName());

        // Null / empty treeUri should clear and never store dangling displayName
        realStore.setLocation(SD_TREE_URI, "SD Card");
        assertEquals(SD_TREE_URI, realStore.getTreeUri());
        assertEquals("SD Card", realStore.getDisplayName());

        realStore.setLocation("", "ShouldNotPersist");
        assertNull(realStore.getTreeUri());
        assertNull(realStore.getDisplayName());

        realStore.setLocation(null, "ShouldAlsoNotPersist");
        assertNull(realStore.getTreeUri());
        assertNull(realStore.getDisplayName());

        // Empty displayName should normalize to null
        realStore.setLocation(SD_TREE_URI, "");
        assertEquals(SD_TREE_URI, realStore.getTreeUri());
        assertNull(realStore.getDisplayName());

        // Concurrent readers & writers
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            tasks.add(new Callable<Void>() {
                @Override
                public Void call() {
                    for (int i = 0; i < 200; i++) {
                        if ((i + tid) % 3 == 0) {
                            realStore.clear();
                        } else {
                            String uri = "content://tree/" + tid + "_" + i;
                            realStore.setLocation(uri, "Folder " + tid);
                        }
                        realStore.getTreeUri();
                        realStore.getDisplayName();
                    }
                    return null;
                }
            });
        }
        List<Future<Void>> results = pool.invokeAll(tasks);
        for (Future<Void> r : results) {
            r.get(5, TimeUnit.SECONDS);
        }
        pool.shutdown();

        // Once quiescent, state must be internally consistent
        if (realStore.getTreeUri() == null) {
            assertNull("DisplayName must be null when treeUri is null", realStore.getDisplayName());
        } else {
            assertNotNull(realStore.getDisplayName());
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Fakes
    // -------------------------------------------------------------------------

    private static Context createInMemorySharedPrefsContext() {
        final Map<String, Object> backing = new HashMap<>();

        final SharedPreferences prefsProxy = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("getString".equals(name)) {
                            synchronized (backing) {
                                Object val = backing.get(args[0]);
                                return (val instanceof String) ? (String) val : (String) args[1];
                            }
                        } else if ("edit".equals(name)) {
                            InvocationHandler editorHandler = new InvocationHandler() {
                                private final Map<String, Object> staged = new HashMap<>();
                                private final Set<String> removals = new HashSet<>();
                                private boolean clearAll = false;

                                @Override
                                public Object invoke(Object editorProxy, Method editorMethod, Object[] editorArgs) {
                                    String editorMethodName = editorMethod.getName();
                                    if ("putString".equals(editorMethodName)) {
                                        String key = (String) editorArgs[0];
                                        String val = (String) editorArgs[1];
                                        if (val == null) {
                                            removals.add(key);
                                            staged.remove(key);
                                        } else {
                                            staged.put(key, val);
                                            removals.remove(key);
                                        }
                                        return editorProxy;
                                    } else if ("remove".equals(editorMethodName)) {
                                        String key = (String) editorArgs[0];
                                        removals.add(key);
                                        staged.remove(key);
                                        return editorProxy;
                                    } else if ("clear".equals(editorMethodName)) {
                                        clearAll = true;
                                        staged.clear();
                                        removals.clear();
                                        return editorProxy;
                                    } else if ("apply".equals(editorMethodName) || "commit".equals(editorMethodName)) {
                                        synchronized (backing) {
                                            if (clearAll) {
                                                backing.clear();
                                            }
                                            for (String r : removals) {
                                                backing.remove(r);
                                            }
                                            backing.putAll(staged);
                                        }
                                        return "commit".equals(editorMethodName) ? Boolean.TRUE : null;
                                    }
                                    return null;
                                }
                            };
                            return Proxy.newProxyInstance(
                                    SharedPreferences.Editor.class.getClassLoader(),
                                    new Class<?>[]{SharedPreferences.Editor.class},
                                    editorHandler
                            );
                        }
                        return null;
                    }
                }
        );

        return new ContextWrapper(null) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return prefsProxy;
            }
        };
    }

    private static final class InMemoryStore implements StorageLocationStore {
        private String treeUri;
        private String displayName;

        @Override
        public synchronized String getTreeUri() {
            return (treeUri == null || treeUri.isEmpty()) ? null : treeUri;
        }

        @Override
        public synchronized String getDisplayName() {
            if (getTreeUri() == null) return null;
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

    private static final class Handle {
        final String name;
        final ByteArrayOutputStream baos;

        Handle(String name, ByteArrayOutputStream baos) {
            this.name = name;
            this.baos = baos;
        }
    }

    private static final class ChallengerGateway implements SaveDestinationGateway {
        volatile boolean externalAvailable = false;
        volatile long externalFreeBytes = 1024L * MB;
        volatile long internalFreeBytes = 1024L * MB;
        volatile long externalFailAfterBytes = -1L;
        volatile boolean externalFailOnClose = false;
        volatile boolean externalThrowRuntimeOnAbortClose = false;
        volatile String externalActualFilenameOverride = null;
        volatile String internalActualFilenameOverride = null;
        volatile IOException internalOpenIoException = null;

        final AtomicInteger externalAbortCount = new AtomicInteger(0);
        final Map<String, byte[]> externalFiles = Collections.synchronizedMap(new LinkedHashMap<String, byte[]>());
        final Map<String, byte[]> internalFiles = Collections.synchronizedMap(new LinkedHashMap<String, byte[]>());

        @Override
        public boolean isExternalAvailable(String treeUri) {
            return treeUri != null && !treeUri.isEmpty() && externalAvailable;
        }

        @Override
        public boolean hasSufficientExternalSpace(String treeUri, long requiredBytes) {
            return externalFreeBytes >= requiredBytes;
        }

        @Override
        public boolean hasSufficientInternalSpace(long requiredBytes) {
            return internalFreeBytes >= requiredBytes;
        }

        @Override
        public OutputTarget openExternalTarget(String treeUri, String filename, String mimeType) {
            String actual = (externalActualFilenameOverride != null) ? externalActualFilenameOverride : filename;
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            OutputStream stream = new FilterOutputStream(baos) {
                private long written = 0L;
                private int closeCalls = 0;

                @Override
                public void write(int b) throws IOException {
                    if (externalFailAfterBytes >= 0 && written + 1 > externalFailAfterBytes) {
                        throw new IOException("ENOSPC");
                    }
                    out.write(b);
                    written++;
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (externalFailAfterBytes >= 0 && written + len > externalFailAfterBytes) {
                        throw new IOException("ENOSPC");
                    }
                    out.write(b, off, len);
                    written += len;
                }

                @Override
                public void close() throws IOException {
                    closeCalls++;
                    if (closeCalls == 1 && externalFailOnClose) {
                        throw new IOException("Disconnect on close");
                    }
                    if (closeCalls >= 2 && externalThrowRuntimeOnAbortClose) {
                        throw new IllegalStateException("Already broken fd on abort close");
                    }
                    super.close();
                }
            };
            return new OutputTarget(stream, null, "fake://ext/" + actual, actual, true, new Handle(actual, baos));
        }

        @Override
        public OutputTarget openInternalTarget(String filename, String mimeType, int orientation) throws IOException {
            if (internalOpenIoException != null) {
                throw internalOpenIoException;
            }
            String actual = (internalActualFilenameOverride != null) ? internalActualFilenameOverride : filename;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            return new OutputTarget(baos, null, "fake://int/" + actual, actual, false, new Handle(actual, baos));
        }

        @Override
        public void commitTarget(OutputTarget target) {
            Handle h = (Handle) target.platformHandle;
            if (target.external) {
                externalFiles.put(h.name, h.baos.toByteArray());
            } else {
                internalFiles.put(h.name, h.baos.toByteArray());
            }
        }

        @Override
        public void abortTarget(OutputTarget target) {
            if (target == null) return;
            if (target.stream != null) {
                try {
                    target.stream.close();
                } catch (Exception ignored) {
                }
            }
            if (target.external) {
                externalAbortCount.incrementAndGet();
            }
        }
    }
}
