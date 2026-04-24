package jetbrains.filedownloader;

public record DownloadConfig(int chunkSize, int threadCount) {

    public static final int DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024;

    public static DownloadConfig defaults() {
        return new DownloadConfig(DEFAULT_CHUNK_SIZE, Runtime.getRuntime().availableProcessors());
    }

    public static DownloadConfig withChunkSize(int chunkSize) {
        return new DownloadConfig(chunkSize, Runtime.getRuntime().availableProcessors());
    }
}
