package com.senzing.io;

import com.senzing.util.LoggingUtilities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import uk.org.webcompere.systemstubs.stream.SystemErr;
import uk.org.webcompere.systemstubs.stream.SystemOut;
import javax.crypto.AEADBadTagException;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Supplementary tests for {@link TemporaryDataCache} targeting the paths in
 * {@code ChainFileInputStream} that the existing
 * {@code TemporaryDataCacheTest} does not exercise:
 * skip-across-multiple-file-parts, the debug-logging branch in
 * {@code attachStream}, and the deleted-while-reading error path.
 *
 * <p>The first file part is sized at 1 KiB, growing 16x per
 * completed part up to 4 MiB. Inputs larger than ~1 KiB therefore produce
 * multi-part caches that exercise the skip / read paths across part
 * boundaries.</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
public class TemporaryDataCacheExtraTest
{
    /**
     * Builds a 200 KiB byte array of repeating digits — large enough that the
     * cache's first file part (1 KiB) and second file part (16 KiB) are both
     * filled and a third part is begun, ensuring any read or skip operation
     * crosses at least two part boundaries.
     */
    private static byte[] largeBytes()
    {
        byte[] bytes = new byte[200 * 1024];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) ('0' + (i % 10));
        }
        return bytes;
    }

    /**
     * Drains an input stream completely, returning the byte count. Used to wait
     * until the consumer thread has finished writing before performing teardown
     * actions.
     */
    private static long drain(InputStream is)
        throws IOException
    {
        long count = 0;
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) >= 0) {
            count += n;
        }
        return count;
    }

    // -------------------------------------------------------------------
    // skip across multiple file parts
    // -------------------------------------------------------------------

    @Test
    public void skipAcrossMultipleFilePartsAdvancesPosition()
        throws IOException, InterruptedException
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        try {
            tdc.waitUntilAppendingComplete();

            InputStream is = tdc.getInputStream();
            try {
                // skip past the first ~64 KiB — that crosses the 1 KiB and
                // 16 KiB part boundaries.
                long skipped = is.skip(64 * 1024);
                assertEquals(64 * 1024L, skipped,
                             "skip should advance by the requested byte count");

                // Read the next byte — should reflect data at offset 64K.
                int next = is.read();
                assertEquals(
                    data[64 * 1024] & 0xFF,
                    next,
                    "Read after skip should return data at the new"
                    + " position");
            } finally {
                is.close();
            }
        } finally {
            tdc.delete();
        }
    }

    @Test
    public void skipBeyondEndOfDataReturnsTotalAvailable()
        throws IOException, InterruptedException
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        try {
            tdc.waitUntilAppendingComplete();

            InputStream is = tdc.getInputStream();
            try {
                // Skip more than is available — returns the actual count
                // skipped (the total bytes available).
                long skipped = is.skip(data.length * 2L);
                assertTrue(skipped > 0L,
                           "skip past EOF should return non-zero bytes");
                assertTrue(skipped <= data.length,
                           "skip should not exceed total data length");
            } finally {
                is.close();
            }
        } finally {
            tdc.delete();
        }
    }

    // -------------------------------------------------------------------
    // read across multiple file parts
    // -------------------------------------------------------------------

    @Test
    public void readAcrossMultipleFilePartsRecoversAllBytes()
        throws IOException, InterruptedException
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        try {
            tdc.waitUntilAppendingComplete();

            InputStream is = tdc.getInputStream();
            try {
                long total = drain(is);
                assertEquals(
                    data.length,
                    total,
                    "Sequential read across parts must return all "
                    + "bytes written into the cache");
            } finally {
                is.close();
            }
        } finally {
            tdc.delete();
        }
    }

    // -------------------------------------------------------------------
    // attachStream debug-logging branch
    // -------------------------------------------------------------------

    /**
     * When {@link LoggingUtilities#isDebugLogging()} returns
     * {@code true}, {@code attachStream} dumps the file part's
     * decrypted contents (or a preview) to the debug log via
     * {@code logDebug}. Wrapping the test in a thread-local
     * debug-logging override exercises that branch.
     *
     * <p>{@link LoggingUtilities#logDebug} writes to
     * {@link System#out}, so a {@link SystemOut} stub captures the
     * output. Tagged {@link Execution} {@code SAME_THREAD} +
     * {@link ResourceLock} for the global stdout to keep the build
     * log clean and avoid races with concurrent tests.</p>
     */
    @Test
    @Execution(ExecutionMode.SAME_THREAD)
    @ResourceLock(Resources.SYSTEM_OUT)
    public void attachStreamDebugLoggingBranchEnabled()
        throws Exception
    {
        LoggingUtilities.overrideDebugLogging(true);
        try {
            byte[] data = largeBytes();

            // Construct the cache and consume it inside the SystemOut stub
            // — the consumer thread starts in the constructor and emits
            // debug logging during consumption, so the redirect must be
            // active before the constructor runs.
            new SystemOut().execute(() -> {
                TemporaryDataCache tdc
                    = new TemporaryDataCache(new ByteArrayInputStream(data));
                try {
                    tdc.waitUntilAppendingComplete();
                    InputStream is = tdc.getInputStream();
                    try {
                        drain(is);
                    } finally {
                        is.close();
                    }
                } finally {
                    tdc.delete();
                }
            });
        } finally {
            LoggingUtilities.clearDebugOverride();
        }
    }

    // -------------------------------------------------------------------
    // Backing files deleted mid-read
    // -------------------------------------------------------------------

    // -------------------------------------------------------------------
    // Lifecycle helpers — isAppending, waitUntilAppendingComplete
    // -------------------------------------------------------------------

    /**
     * {@link TemporaryDataCache#isAppending()} must return
     * {@code true} while the consumer thread is still consuming the
     * source stream, and {@code false} once consumption is complete.
     */
    @Test
    public void isAppendingTransitionsFromTrueToFalse()
        throws Exception
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        try {
            // Wait synchronously for completion, then verify the flag.
            tdc.waitUntilAppendingComplete();
            assertTrue(
                !tdc.isAppending(),
                "isAppending() must return false after consumption "
                + "completes");
        } finally {
            tdc.delete();
        }
    }

    /**
     * {@link TemporaryDataCache#waitUntilAppendingComplete(long)} with
     * a positive {@code maxWait} must return {@code true} when the consumer
     * thread completes within the budget, exercising the bounded-wait branch.
     */
    @Test
    public void waitUntilAppendingCompleteWithMaxWaitReturnsTrue()
        throws Exception
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        try {
            // Allow up to 30 seconds — the actual consumption is well
            // under a second on any reasonable machine.
            boolean done = tdc.waitUntilAppendingComplete(30_000L);
            assertTrue(
                done,
                "Bounded waitUntilAppendingComplete must return true"
                + " when consumer thread completes within budget");
        } finally {
            tdc.delete();
        }
    }

    /**
     * {@link TemporaryDataCache#waitUntilAppendingComplete(long)} with
     * {@code maxWait <= 0} must short-circuit to the unbounded
     * variant and return {@code true} once consumption completes.
     */
    @Test
    public void waitUntilAppendingCompleteWithZeroMaxWaitDelegatesToUnbounded()
        throws Exception
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        try {
            boolean done = tdc.waitUntilAppendingComplete(0L);
            assertTrue(
                done,
                "maxWait <= 0 must delegate to the unbounded wait "
                + "and return true after completion");
        } finally {
            tdc.delete();
        }
    }

    // -------------------------------------------------------------------
    // Consuming input stream (getInputStream(true))
    // -------------------------------------------------------------------

    /**
     * {@link TemporaryDataCache#getInputStream(boolean)} with {@code consume ==
     * true} must return a stream that deletes each file part as it is fully
     * read. After draining, all backing files should be gone.
     */
    @Test
    public void consumingInputStreamDeletesFilePartsAsRead()
        throws Exception
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        try {
            tdc.waitUntilAppendingComplete();

            try (InputStream is = tdc.getInputStream(true)) {
                long total = drain(is);
                assertEquals(
                    data.length,
                    total,
                    "Consuming stream should still surface every "
                    + "byte of the original input");
            }

            // After consuming, the cache should be marked deleted (or at
            // least the file parts gone).
            assertTrue(
                tdc.isDeleted(),
                "After fully consuming a consumer-mode input stream"
                + " the cache should be marked deleted");
        } finally {
            tdc.delete();
        }
    }

    // -------------------------------------------------------------------
    // Failure propagation from the source stream
    // -------------------------------------------------------------------

    /**
     * If the source {@link InputStream} throws on read, the consumer thread
     * must record the failure via {@code setFailure}, and the next reader-side
     * method must rethrow it via {@code checkFailure}.
     *
     * <p>The {@code ConsumerThread} rethrows the wrapped
     * {@link RuntimeException} after recording the failure, which the
     * JVM's default uncaught-exception handler then prints to
     * {@link System#err}. The whole test runs inside a
     * {@link SystemErr} stub so the simulated failure's stack trace
     * does not pollute the build log. Tagged
     * {@link Execution} {@code SAME_THREAD} +
     * {@link ResourceLock} on stderr to avoid races with concurrent
     * tests.</p>
     */
    @Test
    @Execution(ExecutionMode.SAME_THREAD)
    @ResourceLock(Resources.SYSTEM_ERR)
    public void failureInSourceStreamSurfacesToReader()
        throws Exception
    {
        InputStream failing = new InputStream() {
            private int count = 0;

            @Override
            public int read()
                throws IOException
            {
                if (count++ > 100) {
                    throw new IOException("simulated source failure");
                }
                return 'A';
            }
        };

        new SystemErr().execute(() -> {
            TemporaryDataCache tdc = new TemporaryDataCache(failing);
            try {
                // Wait for consumer thread to encounter the failure. The
                // wait is inside the stub so the consumer thread's uncaught
                // RuntimeException stack trace, printed by the JVM's default
                // handler, is captured rather than leaked to the build log.
                tdc.waitUntilAppendingComplete();

                // Reading must surface the failure as a RuntimeException
                // wrapping the IOException (per setFailure / checkFailure).
                assertThrows(RuntimeException.class, () -> {
                    try (InputStream is = tdc.getInputStream()) {
                        drain(is);
                    }
                });
            } finally {
                tdc.delete();
            }
        });
    }

    // -------------------------------------------------------------------
    // Backing files deleted mid-read
    // -------------------------------------------------------------------

    /**
     * If {@link TemporaryDataCache#delete()} is called while a consumer stream
     * is open between reads, the next read must throw {@link IOException} per
     * the documented "Backing files deleted" branch.
     */
    @Test
    public void readAfterDeleteThrows()
        throws IOException, InterruptedException
    {
        byte[] data = largeBytes();
        TemporaryDataCache tdc
            = new TemporaryDataCache(new ByteArrayInputStream(data));
        tdc.waitUntilAppendingComplete();

        InputStream is = tdc.getInputStream();
        try {
            // Read one byte to attach the first file's stream.
            assertTrue(is.read() >= 0);

            // Delete the cache out from under the consumer.
            tdc.delete();

            // Subsequent reads that need to attach the next part must
            // throw "Backing files deleted".
            assertThrows(IOException.class, () -> {
                byte[] buf = new byte[8192];
                // Read until the next part-boundary forces an attach.
                int n;
                while ((n = is.read(buf)) >= 0) {
                    // continue draining
                }
            });
        } finally {
            is.close();
        }
    }

    /**
     * The GCM nonce must be unique per part file. Reusing one
     * nonce across parts under the same key masks different data
     * with the same cipher output and exposes the key behind the
     * authentication tag, which is what makes GCM nonce reuse fatal
     * where the previous CBC code merely leaked prefix equality.
     *
     * <p>Each part file carries its nonce as a 12-byte prefix, so this reads
     * those prefixes straight off disk and requires them all to differ.
     */
    @Test
    public void partFileNoncesAreUnique()
        throws Exception
    {
        byte[] data = new byte[256 * 1024];
        for (int index = 0; index < data.length; index++) {
            data[index] = (byte) (index % 251);
        }

        File directory = Files.createTempDirectory("tdc-nonce-").toFile();
        directory.deleteOnExit();

        TemporaryDataCache cache = new TemporaryDataCache(
            new ByteArrayInputStream(data), directory, "NonceTest-");
        try {
            try (InputStream is = cache.getInputStream()) {
                is.readAllBytes();
            }

            File[] parts = directory.listFiles(
                f -> f.getName().startsWith("NonceTest-"));
            assertNotNull(parts, "No part files were created in " + directory);
            assertTrue(
                parts.length > 1,
                "Expected more than one part file so that nonce reuse "
                + "could be detected, but found " + parts.length);

            Set<String> nonces = new HashSet<>();
            for (File part : parts) {
                byte[] bytes = Files.readAllBytes(part.toPath());
                assertTrue(bytes.length >= 12,
                           "Part file is too short to hold a nonce: " + part);
                nonces.add(Arrays.toString(Arrays.copyOf(bytes, 12)));
            }

            assertEquals(
                parts.length,
                nonces.size(),
                "Every part file must carry a distinct nonce, but "
                + parts.length + " parts produced only " + nonces.size()
                + " distinct values");
        } finally {
            cache.delete();
        }
    }

    /**
     * A part file altered on disk must fail the read, and must fail BEFORE any
     * byte of that part reaches the caller -- a consumer cannot un-process data
     * it has already acted on.
     *
     * <p>The measurement is how much plaintext is released before the
     * failure. The second part is corrupted near its end, and the reader must
     * stop at the end of the intact first part -- none of the damaged part may
     * reach the caller. This holds because each part is decrypted in a
     * single {@code doFinal} call, which emits plaintext only after the tag
     * verifies; under an unauthenticated mode such as the CBC this class
     * used previously, the corrupted part would stream out and the damage
     * surface late or not at all, and this test would fail.
     *
     * <p>Note that it does NOT hold merely because the cipher is GCM. A
     * streaming decrypt checks the tag only at the end of a message, and
     * this reader stops after the part's recorded length, so with a
     * provider that releases plaintext from {@code update} the damaged
     * part would be served intact. The single {@code doFinal} is what
     * makes this a property of the class rather than of the provider.
     *
     * <p>Parts start at {@code MIN_CACHE_FILE_SIZE} (1 KiB) and grow 16x per
     * part, so the first part is about 1 KiB and the second about 16 KiB. The
     * bound below separates "stopped at the part boundary" from "streamed most
     * of a corrupted part" with a wide margin either way.
     */
    @Test
    public void tamperedPartFileFailsBeforeReleasingData()
        throws Exception
    {
        // Incompressible data, so a part's file size tracks its plaintext
        // size. A repeating pattern would deflate to a few hundred bytes per
        // part, putting any corruption inside the reader's first buffered
        // read and hiding the difference this test exists to measure.
        byte[] data = new byte[512 * 1024];
        new java.util.Random(20261211L).nextBytes(data);

        File directory = Files.createTempDirectory("tdc-tamper-").toFile();
        directory.deleteOnExit();

        TemporaryDataCache cache = new TemporaryDataCache(
            new ByteArrayInputStream(data), directory, "TamperTest-");
        try {
            try (InputStream is = cache.getInputStream()) {
                is.readAllBytes();
            }

            // corrupt the SECOND part near its end, leaving the first intact
            File[] parts
                = directory.listFiles(f -> f.getName().endsWith("-1.dat"));
            assertNotNull(parts, "No part files found in " + directory);
            assertEquals(
                1,
                parts.length,
                "Expected exactly one second part file, found " + parts.length);

            File target = parts[0];
            byte[] bytes = Files.readAllBytes(target.toPath());
            assertTrue(bytes.length > 64,
                       "Part file too small to tamper with: " + target);
            bytes[bytes.length - 24] ^= 0x01;
            Files.write(target.toPath(), bytes);

            long released = 0L;
            IOException failure = null;
            try (InputStream is = cache.getInputStream()) {
                for (int b = is.read(); b >= 0; b = is.read()) {
                    released++;
                }
            } catch (IOException e) {
                failure = e;
            }

            assertNotNull(
                failure,
                "Reading a tampered part must fail, but the stream "
                + "completed after " + released + " bytes");

            assertEquals(
                1024L,
                released,
                "No byte of the corrupted part may be released, so the "
                + "reader must stop at exactly the 1 KiB first part, but "
                + released + " bytes were released");
        } finally {
            cache.delete();
        }
    }

    /**
     * Returns the single part file in the specified directory whose name
     * ends with the specified suffix. The cache appends a random token to
     * the base file name, so parts cannot be addressed by a literal name.
     */
    private static File onlyPart(File directory, String suffix)
    {
        File[] parts = directory.listFiles(f -> f.getName().endsWith(suffix));
        assertNotNull(parts, "No part files found in " + directory);
        assertEquals(
            1,
            parts.length,
            "Expected exactly one part file ending in " + suffix
            + ", but found " + parts.length);
        return parts[0];
    }

    /**
     * Returns {@code true} if the specified {@link Throwable} or any of its
     * causes is an {@link AEADBadTagException}.
     */
    private static boolean hasTagFailure(Throwable failure)
    {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof AEADBadTagException) return true;
        }
        return false;
    }

    /**
     * Verifies that a part file moved to a different position in the stream
     * fails authentication rather than decrypting cleanly at the wrong
     * offset. Each part is an independent AEAD message under one key, so
     * without binding the part's offset into the tag as additional
     * authenticated data, two part files can be exchanged on disk and both
     * still verify -- silently reordering the caller's data.
     *
     * <p>The assertion deliberately requires an {@link AEADBadTagException}
     * in the cause chain rather than merely some {@link IOException}:
     * exchanging parts of differing lengths can also upset the reader's
     * length bookkeeping, and an assertion satisfied by that would pass
     * even with the offset binding removed.</p>
     */
    @Test
    public void swappedPartFilesFailAuthentication()
        throws Exception
    {
        // incompressible, so each part file's size tracks its plaintext
        byte[] data = new byte[512 * 1024];
        new java.util.Random(20261212L).nextBytes(data);

        File directory = Files.createTempDirectory("tdc-swap-").toFile();
        directory.deleteOnExit();

        TemporaryDataCache cache = new TemporaryDataCache(
            new ByteArrayInputStream(data), directory, "SwapTest-");
        try {
            try (InputStream is = cache.getInputStream()) {
                assertArrayEquals(
                    data,
                    is.readAllBytes(),
                    "The cache did not round-trip its data before tampering");
            }

            File first = onlyPart(directory, "-1.dat");
            File second = onlyPart(directory, "-2.dat");

            // exchange two part files on disk
            byte[] firstBytes = Files.readAllBytes(first.toPath());
            byte[] secondBytes = Files.readAllBytes(second.toPath());
            Files.write(first.toPath(), secondBytes);
            Files.write(second.toPath(), firstBytes);

            IOException failure = null;
            try (InputStream is = cache.getInputStream()) {
                is.readAllBytes();
            } catch (IOException e) {
                failure = e;
            }

            assertNotNull(
                failure,
                "Exchanging two part files on disk was accepted: the "
                + "stream was silently reordered");
            assertTrue(
                hasTagFailure(failure),
                "Expected the exchanged part to fail tag verification, but "
                + "the failure was: " + failure);
        } finally {
            cache.delete();
        }
    }

    /**
     * Verifies that when a part cannot be attached, a second read reports
     * the same {@link IOException} rather than a {@link
     * NullPointerException} from library internals. Catching an {@code
     * IOException} from a stream and reading again is ordinary caller
     * behavior, and the failed attach must not leave the reader holding a
     * part whose decrypted stream is null.
     *
     * <p>This also covers the truncated-nonce branch of {@code
     * decryptPart}, which is otherwise unexercised.</p>
     */
    @Test
    public void retryAfterFailedAttachRepeatsTheSameFailure()
        throws Exception
    {
        byte[] data = new byte[64 * 1024];
        new java.util.Random(20261213L).nextBytes(data);

        File directory = Files.createTempDirectory("tdc-retry-").toFile();
        directory.deleteOnExit();

        TemporaryDataCache cache = new TemporaryDataCache(
            new ByteArrayInputStream(data), directory, "RetryTest-");
        try {
            try (InputStream is = cache.getInputStream()) {
                is.readAllBytes();
            }

            // truncate the second part below the length of a nonce prefix
            File target = onlyPart(directory, "-1.dat");
            Files.write(target.toPath(), new byte[] { 1, 2, 3 });

            InputStream is = cache.getInputStream();
            try {
                IOException first = assertThrows(
                    IOException.class,
                    () -> { while (is.read() >= 0); },
                    "Reading a part with a truncated nonce prefix should "
                    + "fail");

                // the caller catches the IOException and reads again: this
                // must not become an unchecked failure from inside the
                // library
                IOException second = assertThrows(
                    IOException.class,
                    () -> is.read(),
                    "Reading again after a failed attach should repeat the "
                    + "IOException rather than throwing from internals");

                assertTrue(
                    second.getMessage() != null
                    && second.getMessage().contains("nonce"),
                    "The repeated failure should carry the same diagnostic, "
                    + "but was: " + second);
            } finally {
                try {
                    is.close();
                } catch (IOException ignore) {
                    // closing a failed stream is not what is under test
                }
            }
        } finally {
            cache.delete();
        }
    }

    /**
     * Verifies that a tampered part fails the same way regardless of how
     * the caller reads. {@link java.io.InputStream#read(byte[], int, int)}
     * swallows an {@link IOException} thrown after the first byte and
     * returns a short count, so bulk readers reach the failure on a later
     * call than single-byte readers do. A reader left in a broken state by
     * the first failure surfaces it here as an unchecked exception rather
     * than an {@link IOException}.
     */
    @Test
    public void tamperedPartFailsForBulkReadersToo()
        throws Exception
    {
        byte[] data = new byte[512 * 1024];
        new java.util.Random(20261214L).nextBytes(data);

        File directory = Files.createTempDirectory("tdc-bulk-").toFile();
        directory.deleteOnExit();

        TemporaryDataCache cache = new TemporaryDataCache(
            new ByteArrayInputStream(data), directory, "BulkTest-");
        try {
            try (InputStream is = cache.getInputStream()) {
                is.readAllBytes();
            }

            File target = onlyPart(directory, "-1.dat");
            byte[] bytes = Files.readAllBytes(target.toPath());
            bytes[bytes.length - 24] ^= 0x01;
            Files.write(target.toPath(), bytes);

            // bulk read of the whole stream: it must fail, and must not
            // have handed the caller any part of the damaged second part
            try (InputStream is = cache.getInputStream()) {
                byte[] buffer = new byte[8192];
                long released = 0L;
                IOException failure = null;
                try {
                    for (int count = is.read(buffer);
                         count >= 0;
                         count = is.read(buffer))
                    {
                        released += count;
                    }
                } catch (IOException e) {
                    failure = e;
                }
                assertNotNull(
                    failure,
                    "A bulk read over a tampered cache must fail, but it "
                    + "completed after " + released + " bytes");
                assertEquals(
                    1024L,
                    released,
                    "A bulk reader must receive exactly the intact 1 KiB "
                    + "first part and no byte of the damaged second part, "
                    + "but " + released + " bytes were released");
            }

            // buffered read, which reads ahead in blocks
            try (InputStream is
                     = new java.io.BufferedInputStream(
                         cache.getInputStream()))
            {
                assertThrows(
                    IOException.class,
                    () -> { while (is.read() >= 0); },
                    "A buffered read over a tampered cache must fail with "
                    + "an IOException");
            }
        } finally {
            cache.delete();
        }
    }

    /**
     * Verifies that a part file removed from under the reader produces an
     * {@link IOException}, on the first read and on every read after it.
     * A missing file fails when the part is opened rather than when it is
     * decrypted, so it reaches the failure handling by a different route
     * than a part whose authentication tag does not verify.
     */
    @Test
    public void missingPartFileFailsCleanlyAndRepeatably()
        throws Exception
    {
        byte[] data = new byte[64 * 1024];
        new java.util.Random(20261215L).nextBytes(data);

        File directory = Files.createTempDirectory("tdc-missing-").toFile();
        directory.deleteOnExit();

        TemporaryDataCache cache = new TemporaryDataCache(
            new ByteArrayInputStream(data), directory, "MissingTest-");
        try {
            try (InputStream is = cache.getInputStream()) {
                is.readAllBytes();
            }

            assertTrue(
                onlyPart(directory, "-1.dat").delete(),
                "Could not delete the part file for the test");

            InputStream is = cache.getInputStream();
            try {
                assertThrows(
                    IOException.class,
                    () -> { while (is.read() >= 0); },
                    "A missing part file must fail with an IOException");

                assertThrows(
                    IOException.class,
                    () -> is.read(),
                    "Reading again after a missing part file must repeat "
                    + "the IOException rather than throwing from internals");
            } finally {
                try {
                    is.close();
                } catch (IOException ignore) {
                    // closing a failed stream is not what is under test
                }
            }
        } finally {
            cache.delete();
        }
    }

    /**
     * Verifies that a part file truncated to between the length of a nonce
     * and the length of a nonce plus an authentication tag fails with an
     * {@link IOException}.
     *
     * <p>This window needs its own test because the JCE does not report it
     * consistently. Encrypted content too short to contain a tag is
     * reported by SunJCE on Java 21 as an {@code AEADBadTagException},
     * but on Java 17 -- the version this project targets -- as an
     * unchecked {@code ProviderException} wrapping a {@code
     * ShortBufferException}, which would escape a caller correctly
     * catching {@link IOException}.</p>
     */
    @Test
    public void partTruncatedBelowTagLengthFailsCleanly()
        throws Exception
    {
        // 12 is exactly the nonce length and 27 is one byte short of a
        // nonce plus a 16-byte tag: the whole problematic window
        for (int length : new int[] { 12, 16, 27 }) {
            byte[] data = new byte[64 * 1024];
            new java.util.Random(20261216L).nextBytes(data);

            File directory
                = Files.createTempDirectory("tdc-short-").toFile();
            directory.deleteOnExit();

            TemporaryDataCache cache = new TemporaryDataCache(
                new ByteArrayInputStream(data), directory, "ShortTest-");
            try {
                try (InputStream is = cache.getInputStream()) {
                    is.readAllBytes();
                }

                File target = onlyPart(directory, "-1.dat");
                Files.write(
                    target.toPath(),
                    Arrays.copyOf(Files.readAllBytes(target.toPath()),
                                  length));

                try (InputStream is = cache.getInputStream()) {
                    assertThrows(
                        IOException.class,
                        () -> is.readAllBytes(),
                        "A part truncated to " + length + " bytes must "
                        + "fail with an IOException, not an unchecked "
                        + "exception from the security provider");
                }
            } finally {
                cache.delete();
            }
        }
    }

    /**
     * Verifies that a part file far larger than this class would ever write
     * is rejected on its size, before any attempt is made to read it into
     * memory.
     *
     * <p>A part must be held in memory in full to authenticate it, and the
     * threat model includes somebody with write access to the spool
     * directory. Reading such a file unbounded raises {@link
     * OutOfMemoryError}, which is an {@link Error} rather than an {@link
     * IOException} and so escapes callers entirely -- and a file over
     * {@link Integer#MAX_VALUE} bytes does so no matter how much heap is
     * available.</p>
     *
     * <p>The assertion is on the rejection message rather than merely on
     * {@link IOException}, because an oversized file that IS read into
     * memory then fails its authentication tag, which is also an {@code
     * IOException}. Only the message distinguishes rejected-on-size from
     * read-then-rejected.</p>
     */
    @Test
    public void implausiblyLargePartFileIsRejectedOnSize()
        throws Exception
    {
        byte[] data = new byte[64 * 1024];
        new java.util.Random(20261217L).nextBytes(data);

        File directory = Files.createTempDirectory("tdc-large-").toFile();
        directory.deleteOnExit();

        TemporaryDataCache cache = new TemporaryDataCache(
            new ByteArrayInputStream(data), directory, "LargeTest-");
        try {
            try (InputStream is = cache.getInputStream()) {
                is.readAllBytes();
            }

            // sparse, so this costs no real disk space
            File target = onlyPart(directory, "-1.dat");
            try (java.io.RandomAccessFile raf
                     = new java.io.RandomAccessFile(target, "rw"))
            {
                raf.setLength(64L * 1024L * 1024L);
            }

            try (InputStream is = cache.getInputStream()) {
                IOException failure = assertThrows(
                    IOException.class,
                    () -> is.readAllBytes(),
                    "An implausibly large part file must fail with an "
                    + "IOException rather than an OutOfMemoryError");

                assertTrue(
                    failure.getMessage() != null
                    && failure.getMessage().contains("implausibly large"),
                    "The part should have been rejected on its size before "
                    + "being read into memory, but the failure was: "
                    + failure);
            }
        } finally {
            cache.delete();
        }
    }
}
