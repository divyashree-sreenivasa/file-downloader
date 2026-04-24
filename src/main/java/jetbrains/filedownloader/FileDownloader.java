package jetbrains.filedownloader;

import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class FileDownloader {

    private final HttpClient httpClient;

    public FileDownloader() {
        this.httpClient = HttpClient.newHttpClient();
    }

    FileDownloader(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public void download(String url, Path outputPath, DownloadConfig config) throws IOException, InterruptedException {
        long fileSize = fetchFileSize(url);
        int numChunks = (int) Math.ceil((double) fileSize / config.chunkSize());

        ExecutorService pool = Executors.newFixedThreadPool(config.threadCount());
        try {
            List<CompletableFuture<ChunkResult>> futures = new ArrayList<>(numChunks);
            for (int i = 0; i < numChunks; i++) {
                final int index = i;
                final long start = (long) i * config.chunkSize();
                final long end = Math.min(start + config.chunkSize() - 1, fileSize - 1);
                futures.add(CompletableFuture.supplyAsync(() -> downloadChunk(url, index, start, end), pool));
            }

            CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
            all.join();

            ChunkResult[] results = new ChunkResult[numChunks];
            for (int i = 0; i < numChunks; i++) {
                results[i] = futures.get(i).join();
            }

            mergeChunks(results, outputPath);
        } finally {
            pool.shutdown();
        }
    }

    private long fetchFileSize(String url) throws IOException, InterruptedException {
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

    private ChunkResult downloadChunk(String url, int index, long start, long end) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Range", "bytes=" + start + "-" + end)
                    .GET()
                    .build();

            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() != 206) {
                throw new IOException("Expected 206 Partial Content but got " + response.statusCode()
                        + " for range bytes=" + start + "-" + end);
            }

            return new ChunkResult(index, response.body());
        } catch (IOException | InterruptedException e) {
            throw new RuntimeException("Failed to download chunk " + index + " (bytes=" + start + "-" + end + ")", e);
        }
    }

    private void mergeChunks(ChunkResult[] chunks, Path outputPath) throws IOException {
        try (FileOutputStream out = new FileOutputStream(outputPath.toFile())) {
            for (ChunkResult chunk : chunks) {
                out.write(chunk.data());
            }
        }
    }
}
