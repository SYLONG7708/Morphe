package com.sylong.bluem.update;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.BitSet;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/** Downloads the exact bytes declared by the signed channel. The caller verifies the APK before installation. */
public final class ApkTransfer {
    private static final int RANGE_SIZE = 2 * 1024 * 1024;
    private static final int RETRY_RANGE_SIZE = 512 * 1024;
    private static final int RANGE_WORKERS = 8;
    private final String source;
    private final long size;
    private final boolean qa;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Set<HttpURLConnection> connections = ConcurrentHashMap.newKeySet();

    public ApkTransfer(String source, long size, boolean qa) {
        this.source = source;
        this.size = size;
        this.qa = qa;
    }

    public boolean isCancelled() { return cancelled.get(); }

    public void cancel() {
        cancelled.set(true);
        disconnectAll();
    }

    public String download(File destination, LongConsumer progress) throws Exception {
        checkActive();
        if (size >= 2L * RANGE_SIZE) {
            RangeState state = RangeState.read(destination, source, size);
            if (state.complete()) {
                progress.accept(size);
                return "parallel-resumed";
            }
            try {
                String rangeUrl = rangeOrigin();
                if (rangeUrl != null) return downloadRanges(rangeUrl, destination, state, progress);
            } catch (RangeRejected unsupported) {
                checkActive();
            } catch (Exception interrupted) {
                checkActive();
                // Connection loss keeps completed ranges available for the next attempt.
                if (!state.done.isEmpty()) throw interrupted;
            }
        }
        discard(destination);
        progress.accept(0);
        downloadWhole(destination, progress);
        return "single";
    }

    static void discard(File destination) throws IOException {
        Files.deleteIfExists(destination.toPath());
        Files.deleteIfExists(RangeState.index(destination).toPath());
    }

    private static final class RangeRejected extends IOException {
        RangeRejected(String message) { super(message); }
    }

    private static final class RangeState {
        private static final int FORMAT = 0x424d5201;
        private final File file;
        private final String source;
        private final long size;
        private final BitSet done;

        private RangeState(File file, String source, long size, BitSet done) {
            this.file = file;
            this.source = source;
            this.size = size;
            this.done = done;
        }

        static File index(File destination) { return new File(destination.getPath() + ".ranges"); }

        static RangeState read(File destination, String source, long size) {
            File index = index(destination);
            if (destination.length() == size && index.isFile() && index.length() <= 4096) {
                try (DataInputStream input = new DataInputStream(new FileInputStream(index))) {
                    if (input.readInt() == FORMAT && input.readLong() == size && source.equals(input.readUTF())) {
                        int length = input.readUnsignedShort();
                        int chunks = chunks(size);
                        if (length <= (chunks + 7) / 8) {
                            byte[] bits = new byte[length];
                            input.readFully(bits);
                            BitSet done = BitSet.valueOf(bits);
                            if (done.length() <= chunks && input.read() == -1) {
                                return new RangeState(index, source, size, done);
                            }
                        }
                    }
                } catch (IOException incomplete) {
                    // A missing or incomplete checkpoint starts a fresh transfer.
                }
            }
            return new RangeState(index, source, size, new BitSet());
        }

        static int chunks(long size) { return (int) ((size + RANGE_SIZE - 1) / RANGE_SIZE); }

        boolean complete() { return done.cardinality() == chunks(size); }

        long bytes() {
            long total = 0;
            for (int chunk = done.nextSetBit(0); chunk >= 0; chunk = done.nextSetBit(chunk + 1)) {
                total += Math.min(RANGE_SIZE, size - (long) chunk * RANGE_SIZE);
            }
            return total;
        }

        void save(RandomAccessFile data) throws IOException {
            data.getFD().sync();
            File pending = new File(file.getPath() + ".next");
            try {
                try (FileOutputStream bytes = new FileOutputStream(pending);
                     DataOutputStream output = new DataOutputStream(bytes)) {
                    output.writeInt(FORMAT);
                    output.writeLong(size);
                    output.writeUTF(source);
                    byte[] bits = done.toByteArray();
                    output.writeShort(bits.length);
                    output.write(bits);
                    output.flush();
                    bytes.getFD().sync();
                }
                Files.move(pending.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(pending.toPath());
            }
        }
    }

    private void checkActive() throws InterruptedIOException {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Cancelled");
    }

    private HttpURLConnection open(String url, long start, long end) throws Exception {
        checkActive();
        HttpURLConnection connection = start < 0 ? UpdatePolicy.connect(url, qa)
                : UpdatePolicy.connectRange(url, qa, start, end);
        connections.add(connection);
        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            close(connection);
            checkActive();
        }
        return connection;
    }

    private void close(HttpURLConnection connection) {
        connections.remove(connection);
        connection.disconnect();
    }

    private void disconnectAll() {
        for (HttpURLConnection connection : connections) close(connection);
    }

    private boolean hasRange(HttpURLConnection connection, long start, long end) throws IOException {
        return connection.getResponseCode() == HttpURLConnection.HTTP_PARTIAL
                && ("bytes " + start + "-" + end + "/" + size).equals(connection.getHeaderField("Content-Range"));
    }

    private String rangeOrigin() throws Exception {
        HttpURLConnection connection = open(source, 0, 0);
        try {
            return hasRange(connection, 0, 0) ? connection.getURL().toExternalForm() : null;
        } finally {
            close(connection);
        }
    }

    private String downloadRanges(String rangeUrl, File destination, RangeState state, LongConsumer progress)
            throws Exception {
        int chunks = RangeState.chunks(size);
        int remaining = chunks - state.done.cardinality();
        boolean resumed = remaining < chunks;
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(remaining, RANGE_WORKERS));
        try (RandomAccessFile file = new RandomAccessFile(destination, "rw")) {
            file.setLength(size);
            if (!resumed) state.save(file);
            FileChannel channel = file.getChannel();
            CompletionService<Integer> completed = new ExecutorCompletionService<>(pool);
            for (int index = state.done.nextClearBit(0); index < chunks; index = state.done.nextClearBit(index + 1)) {
                int chunk = index;
                long start = (long) chunk * RANGE_SIZE;
                int bytes = (int) Math.min(RANGE_SIZE, size - start);
                completed.submit(() -> {
                    byte[] data = readBlock(rangeUrl, start, bytes);
                    checkActive();
                    ByteBuffer buffer = ByteBuffer.wrap(data);
                    while (buffer.hasRemaining()) {
                        if (channel.write(buffer, start + buffer.position()) <= 0) {
                            throw new IOException("Cannot write APK range");
                        }
                    }
                    return chunk;
                });
            }
            long total = state.bytes();
            progress.accept(total);
            int dirty = 0;
            try {
                for (int i = 0; i < remaining; i++) {
                    checkActive();
                    int chunk = completed.take().get();
                    state.done.set(chunk);
                    dirty++;
                    total += Math.min(RANGE_SIZE, size - (long) chunk * RANGE_SIZE);
                    if (dirty >= RANGE_WORKERS) {
                        state.save(file);
                        dirty = 0;
                    }
                    progress.accept(total);
                }
                checkActive();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
                throw e;
            } finally {
                if (dirty != 0) state.save(file);
            }
            return resumed ? "parallel-resumed" : "parallel";
        } finally {
            pool.shutdownNow();
            disconnectAll();
        }
    }

    private byte[] readBlock(String rangeUrl, long start, int count) throws Exception {
        try {
            return readRange(rangeUrl, start, count);
        } catch (Exception blockFailed) {
            checkActive();
            if (count <= RETRY_RANGE_SIZE) return readRange(source, start, count);
            byte[] buffer = new byte[count];
            for (int offset = 0; offset < count; offset += RETRY_RANGE_SIZE) {
                int bytes = Math.min(RETRY_RANGE_SIZE, count - offset);
                byte[] part;
                try {
                    part = readRange(rangeUrl, start + offset, bytes);
                } catch (Exception retryFromSource) {
                    part = readRange(source, start + offset, bytes);
                }
                System.arraycopy(part, 0, buffer, offset, part.length);
            }
            return buffer;
        }
    }

    private byte[] readRange(String url, long start, int count) throws Exception {
        long end = start + count - 1;
        HttpURLConnection connection = open(url, start, end);
        try {
            if (!hasRange(connection, start, end)) throw new RangeRejected("APK byte range mismatch");
            long length = connection.getContentLengthLong();
            if (length != -1 && length != count) throw new RangeRejected("Wrong APK range length");
            long deadline = System.nanoTime() + 15_000_000_000L;
            try (InputStream body = connection.getInputStream()) {
                byte[] bytes = new byte[count];
                int offset = 0;
                while (offset < count) {
                    checkActive();
                    int read = body.read(bytes, offset, Math.min(count - offset, 131072));
                    if (read == -1) throw new IOException("Incomplete APK range");
                    offset += read;
                    if (System.nanoTime() > deadline) throw new IOException("APK range read deadline");
                }
                return bytes;
            }
        } finally {
            close(connection);
        }
    }

    private void downloadWhole(File destination, LongConsumer progress) throws Exception {
        HttpURLConnection connection = open(source, -1, -1);
        try {
            long expected = connection.getContentLengthLong();
            if (expected != -1 && expected != size) throw new IOException("Wrong download size");
            long total = 0;
            try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[131072];
                for (int count; (count = input.read(buffer)) != -1;) {
                    checkActive();
                    total += count;
                    if (total > size) throw new IOException("Oversized APK");
                    output.write(buffer, 0, count);
                    progress.accept(total);
                }
                if (total != size) throw new IOException("Incomplete APK");
                output.getFD().sync();
            }
        } finally {
            close(connection);
        }
    }
}

