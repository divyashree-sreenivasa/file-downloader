package jetbrains.filedownloader;

public record DownloadConfig(int chunkSize, int threadCount) {

    public static final int DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024;

    // Compact constructor — validates on construction rather than failing mysteriously later
    public DownloadConfig {
        if (chunkSize <= 0)  throw new IllegalArgumentException("chunkSize must be > 0, got: " + chunkSize);
        if (threadCount <= 0) throw new IllegalArgumentException("threadCount must be > 0, got: " + threadCount);
    }

    public static DownloadConfig defaults() {
        return new DownloadConfig(DEFAULT_CHUNK_SIZE, Runtime.getRuntime().availableProcessors());
    }

    public static DownloadConfig withChunkSize(int chunkSize) {
        return new DownloadConfig(chunkSize, Runtime.getRuntime().availableProcessors());
    }
}
