import com.sylong.bluem.update.ApkTransfer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class ApkTransferTest {
    private static final byte[] BODY = new byte[7 * 1024 * 1024 + 123];
    private static final AtomicInteger ACTIVE = new AtomicInteger();
    private static final AtomicInteger PEAK = new AtomicInteger();
    private static final AtomicInteger SPLIT_REQUESTS = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        new Random(524288).nextBytes(BODY);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8873), 0);
        ExecutorService workers = Executors.newFixedThreadPool(12);
        server.setExecutor(workers);
        server.createContext("/parallel", exchange -> serve(exchange, "parallel"));
        server.createContext("/resume", exchange -> serve(exchange, "parallel"));
        server.createContext("/split", exchange -> serve(exchange, "split"));
        server.createContext("/single", exchange -> serve(exchange, "single"));
        server.createContext("/bad-range", exchange -> serve(exchange, "bad-range"));
        server.start();
        Path temporary = Files.createTempFile("bluem-transfer-", ".apk");
        try {
            checkDownload("parallel", "parallel", temporary);
            require(PEAK.get() > 1, "parallel workers did not overlap");
            checkDownload("split", "parallel", temporary);
            require(SPLIT_REQUESTS.get() > 0, "failed range did not retry in smaller pieces");
            checkDownload("single", "single", temporary);
            checkDownload("bad-range", "single", temporary);
            String resumeUrl = "http://127.0.0.1:8873/resume";
            ApkTransfer first = new ApkTransfer(resumeUrl, BODY.length, true);
            try {
                first.download(temporary.toFile(), count -> { if (count > 0) first.cancel(); });
                throw new AssertionError("interrupted transfer unexpectedly completed");
            } catch (java.io.InterruptedIOException expected) {
                require(first.isCancelled(), "mid-transfer pause not recorded");
            }
            long[] firstProgress = {-1};
            String mode = new ApkTransfer(resumeUrl, BODY.length, true).download(temporary.toFile(),
                count -> { if (firstProgress[0] < 0) firstProgress[0] = count; });
            require("parallel-resumed".equals(mode) && firstProgress[0] > 0, "saved ranges were not resumed");
            require(Arrays.equals(BODY, Files.readAllBytes(temporary)), "resumed bytes differ");
            ApkTransfer cancelled = new ApkTransfer("http://127.0.0.1:8873/parallel", BODY.length, true);
            cancelled.cancel();
            try {
                cancelled.download(temporary.toFile(), ignored -> {});
                throw new AssertionError("cancelled transfer accepted");
            } catch (java.io.InterruptedIOException expected) {
                require(cancelled.isCancelled(), "cancellation state not recorded");
            }
            System.out.println("ApkTransferTest: concurrent ranges, smaller retries, HTTP 200 fallback, malformed range fallback, durable resume, cancellation PASS");
        } finally {
            server.stop(0);
            workers.shutdownNow();
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(Path.of(temporary.toString() + ".ranges"));
        }
    }

    private static void checkDownload(String route, String mode, Path destination) throws Exception {
        ApkTransfer transfer = new ApkTransfer("http://127.0.0.1:8873/" + route, BODY.length, true);
        long[] progress = {0};
        String actual = transfer.download(destination.toFile(), bytes -> progress[0] = bytes);
        require(mode.equals(actual), "unexpected transfer mode for " + route);
        require(progress[0] == BODY.length, "incomplete progress for " + route);
        require(Arrays.equals(BODY, Files.readAllBytes(destination)), "download changed bytes for " + route);
    }

    private static void serve(HttpExchange exchange, String behavior) throws IOException {
        try {
            String range = exchange.getRequestHeaders().getFirst("Range");
            if (range == null || "single".equals(behavior)) {
                exchange.sendResponseHeaders(200, BODY.length);
                exchange.getResponseBody().write(BODY);
                return;
            }
            String[] parts = range.substring("bytes=".length()).split("-");
            int start = Integer.parseInt(parts[0]);
            int last = Integer.parseInt(parts[1]);
            int length = last - start + 1;
            if (length > 1 && "split".equals(behavior)) {
                if (length > 512 * 1024) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                SPLIT_REQUESTS.incrementAndGet();
            }
            int inProgress = ACTIVE.incrementAndGet();
            try {
                PEAK.accumulateAndGet(inProgress, Math::max);
                if (length > 1) {
                    try { Thread.sleep(60); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
                int declared = length > 1 && "bad-range".equals(behavior) ? last - 1 : last;
                exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + declared + "/" + BODY.length);
                exchange.sendResponseHeaders(206, length);
                exchange.getResponseBody().write(BODY, start, length);
            } finally {
                ACTIVE.decrementAndGet();
            }
        } finally {
            exchange.close();
        }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}

