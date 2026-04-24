package jetbrains.filedownloader;

import java.nio.file.Path;

public class Main {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: ./gradlew run --args='<url> [output-file] [chunk-size-bytes]'");
            System.err.println("Example: ./gradlew run --args='http://localhost:8080/myfile.zip'");
            System.exit(1);
        }

        String url = args[0];
        String outputFileName = args.length >= 2 ? args[1] : inferFileName(url);
        Path outputPath = Path.of(outputFileName);

        DownloadConfig config = args.length >= 3
                ? DownloadConfig.withChunkSize(Integer.parseInt(args[2]))
                : DownloadConfig.defaults();

        System.out.println("Downloading: " + url);
        System.out.println("Output:      " + outputPath.toAbsolutePath());
        System.out.printf("Chunk size:  %,d bytes | Threads: %d%n", config.chunkSize(), config.threadCount());

        long start = System.currentTimeMillis();
        new FileDownloader().download(url, outputPath, config);
        long elapsed = System.currentTimeMillis() - start;

        long bytes = outputPath.toFile().length();
        System.out.printf("Done: %,d bytes in %d ms (%.1f MB/s)%n",
                bytes, elapsed, (bytes / 1024.0 / 1024.0) / (elapsed / 1000.0));
    }

    private static String inferFileName(String url) {
        String path = url.replaceAll("[?#].*", "");
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.isEmpty() ? "downloaded_file" : name;
    }
}
