package com.sylong.bluem.update;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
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
            try {
                String rangeUrl = rangeOrigin();
                if (rangeUrl != null) {
                    downloadRanges(rangeUrl, destination, progress);
                    return "parallel";
                }
            } catch (Exception parallelUnavailable) {
                checkActive();
            }
        }
        progress.accept(0);
        downloadWhole(destination, progress);
        return "single";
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

    private void downloadRanges(String rangeUrl, File destination, LongConsumer progress) throws Exception {
        int chunks = (int) ((size + RANGE_SIZE - 1) / RANGE_SIZE);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(chunks, RANGE_WORKERS));
        try (RandomAccessFile file = new RandomAccessFile(destination, "rw")) {
            file.setLength(size);
            FileChannel channel = file.getChannel();
            CompletionService<Integer> completed = new ExecutorCompletionService<>(pool);
            for (long offset = 0; offset < size; offset += RANGE_SIZE) {
                long start = offset;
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
                    return data.length;
                });
            }
            long total = 0;
            for (int i = 0; i < chunks; i++) {
                total += completed.take().get();
                progress.accept(total);
            }
            checkActive();
            file.getFD().sync();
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
            if (!hasRange(connection, start, end)) throw new IOException("APK byte range mismatch");
            long length = connection.getContentLengthLong();
            if (length != -1 && length != count) throw new IOException("Wrong APK range length");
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

