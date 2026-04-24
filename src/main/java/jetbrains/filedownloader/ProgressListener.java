package jetbrains.filedownloader;

@FunctionalInterface
public interface ProgressListener {
    /**
     * Called as bytes are received for a chunk.
     *
     * @param chunkIndex index of the chunk being downloaded
     * @param bytesReceived number of bytes just received in this callback
     */
    void onProgress(int chunkIndex, long bytesReceived);
}
