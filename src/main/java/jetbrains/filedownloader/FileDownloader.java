package jetbrains.filedownloader;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

public class FileDownloader {

    private final HttpClient httpClient;

    public FileDownloader() {
        // Force HTTP/1.1 so each chunk gets its own TCP connection.
        // HTTP/2 (the default) multiplexes all requests over one connection,
        // which serialises the downloads and defeats the parallel chunking.
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    FileDownloader(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    /** Convenience overload — no progress reporting. */
    public void download(String url, Path outputPath, DownloadConfig config)
            throws IOException, InterruptedException {
        long fileSize = getFileSize(url);
        download(url, outputPath, config, fileSize, null);
    }

    /** Convenience overload — progress reporting, file size fetched internally. */
    public void download(String url, Path outputPath, DownloadConfig config, ProgressListener listener)
            throws IOException, InterruptedException {
        long fileSize = getFileSize(url);
        download(url, outputPath, config, fileSize, listener);
    }

    /**
     * Core download method. Accepts a pre-fetched {@code fileSize} so callers that
     * already called {@link #getFileSize} (e.g. to set up a progress display) don't
     * trigger a second HEAD request.
     */
    public void download(String url, Path outputPath, DownloadConfig config,
                         long fileSize, ProgressListener listener)
            throws IOException, InterruptedException {

        int numChunks = (int) Math.ceil((double) fileSize / config.chunkSize());

        // Pre-allocate the output file at the correct size so all threads can
        // write their chunks directly to the right byte offset in parallel.
        // FileChannel.write(buffer, position) is thread-safe for non-overlapping positions.
        try (FileChannel channel = FileChannel.open(outputPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE)) {

            channel.truncate(fileSize);

            ExecutorService pool = Executors.newFixedThreadPool(config.threadCount());
            try {
                List<CompletableFuture<Void>> futures = new ArrayList<>(numChunks);
                for (int i = 0; i < numChunks; i++) {
                    final int index = i;
                    final long start = (long) i * config.chunkSize();
                    final long end = Math.min(start + config.chunkSize() - 1, fileSize - 1);
                    futures.add(CompletableFuture.runAsync(
                            () -> downloadAndWrite(url, index, start, end, channel, listener), pool));
                }
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            } catch (Exception e) {
                // Interrupt running tasks and wait for them to stop before the
                // try-with-resources closes the FileChannel, otherwise tasks still
                // writing get a ClosedChannelException on top of the real error.
                pool.shutdownNow();
                try { pool.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                try { Files.deleteIfExists(outputPath); } catch (IOException ignored) {}
                throw e;
            } finally {
                pool.shutdown();
            }
        }
    }

    /** Returns the remote file size in bytes, and validates that the server supports range requests. */
    public long getFileSize(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());

        if (response.statusCode() != 200) {
            throw new IOException("HEAD request failed with HTTP " + response.statusCode() + " for URL: " + url);
        }

        String acceptRanges = response.headers().firstValue("Accept-Ranges").orElse("");
        if (!acceptRanges.equalsIgnoreCase("bytes")) {
            throw new IllegalArgumentException("Server does not support byte-range requests (Accept-Ranges: bytes missing)");
        }

        String contentLength = response.headers().firstValue("Content-Length")
                .orElseThrow(() -> new IOException("Content-Length header missing"));
        return Long.parseLong(contentLength);
    }

    private void downloadAndWrite(String url, int index, long start, long end,
                                  FileChannel outputChannel, ProgressListener listener) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Range", "bytes=" + start + "-" + end)
                    .GET()
                    .build();

            LongConsumer onBytes = listener != null
                    ? bytes -> listener.onProgress(index, bytes)
                    : bytes -> {};

            HttpResponse<Void> response = httpClient.send(request,
                    streamingWriteHandler(outputChannel, start, onBytes));

            if (response.statusCode() != 206) {
                throw new IOException("Expected 206 Partial Content but got " + response.statusCode()
                        + " for range bytes=" + start + "-" + end);
            }

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new RuntimeException("Failed to download chunk " + index + " (bytes=" + start + "-" + end + ")", e);
        }
    }

    /**
     * A BodyHandler that streams the HTTP response body directly to a FileChannel
     * at the given offset, firing {@code onBytes} as each buffer arrives.
     * Uses Flow backpressure (request(1) per batch) so a slow disk naturally
     * throttles the download rather than buffering unbounded data in memory.
     */
    private HttpResponse.BodyHandler<Void> streamingWriteHandler(
            FileChannel outputChannel, long startOffset, LongConsumer onBytes) {

        return responseInfo -> new HttpResponse.BodySubscriber<>() {
            private final CompletableFuture<Void> future = new CompletableFuture<>();
            private long currentOffset = startOffset;
            private Flow.Subscription subscription;

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                this.subscription = subscription;
                subscription.request(1);
            }

            @Override
            public void onNext(List<ByteBuffer> items) {
                try {
                    long bytesThisBatch = 0;
                    for (ByteBuffer buffer : items) {
                        bytesThisBatch += buffer.remaining();
                        while (buffer.hasRemaining()) {
                            currentOffset += outputChannel.write(buffer, currentOffset);
                        }
                    }
                    onBytes.accept(bytesThisBatch);
                    subscription.request(1);
                } catch (IOException e) {
                    future.completeExceptionally(e);
                    subscription.cancel();
                }
            }

            @Override
            public void onError(Throwable throwable) {
                future.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                future.complete(null);
            }

            @Override
            public CompletionStage<Void> getBody() {
                return future;
            }
        };
    }
}
