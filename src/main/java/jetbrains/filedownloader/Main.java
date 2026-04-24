package jetbrains.filedownloader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class Main {

    private static final int MAX_CHUNK_BARS = 16;

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args[0].startsWith("-")) {
            System.err.println("Usage: ./gradlew run --args='<url> [options]'");
            System.err.println("Options:");
            System.err.println("  -o, --output <file>         Output file name (default: inferred from URL)");
            System.err.println("  -c, --chunk-size <bytes>    Chunk size in bytes (default: 4194304)");
            System.err.println("  -t, --threads <n>           Number of threads (default: CPU count)");
            System.err.println("Example: ./gradlew run --args='http://localhost:8080/myfile.zip --chunk-size 1048576'");
            System.exit(1);
        }

        String url = args[0];
        String outputFileName = null;
        int chunkSize = DownloadConfig.DEFAULT_CHUNK_SIZE;
        int threads = Runtime.getRuntime().availableProcessors();

        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "-o", "--output"     -> outputFileName = args[++i];
                case "-c", "--chunk-size" -> chunkSize = Integer.parseInt(args[++i]);
                case "-t", "--threads"    -> threads = Integer.parseInt(args[++i]);
                default -> {
                    System.err.println("Unknown option: " + args[i]);
                    System.exit(1);
                }
            }
        }

        Path outputPath = Path.of(outputFileName != null ? outputFileName : inferFileName(url));
        DownloadConfig config = new DownloadConfig(chunkSize, threads);
        FileDownloader downloader = new FileDownloader();

        System.out.println("Downloading: " + url);
        System.out.println("Output:      " + outputPath.toAbsolutePath());

        long fileSize = downloader.getFileSize(url);
        int numChunks = (int) Math.ceil((double) fileSize / config.chunkSize());
        boolean showChunkBars = numChunks <= MAX_CHUNK_BARS;

        System.out.printf("File size:   %,d bytes | Chunks: %d | Threads: %d%n%n",
                fileSize, numChunks, config.threadCount());

        long[] chunkSizes = new long[numChunks];
        for (int i = 0; i < numChunks; i++) {
            chunkSizes[i] = Math.min((long) (i + 1) * config.chunkSize(), fileSize)
                    - (long) i * config.chunkSize();
        }

        // Delete the output file on Ctrl+C — otherwise a pre-allocated but incomplete
        // file (potentially gigabytes of zeros) is left on disk.
        AtomicBoolean completed = new AtomicBoolean(false);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!completed.get()) {
                try { Files.deleteIfExists(outputPath); } catch (IOException ignored) {}
            }
        }));

        MultiBarDisplay display = new MultiBarDisplay(numChunks, chunkSizes, fileSize, showChunkBars);
        display.start();

        long start = System.currentTimeMillis();

        downloader.download(url, outputPath, config, fileSize, display::update);

        completed.set(true);
        display.close();

        long elapsed = System.currentTimeMillis() - start;
        long bytes = outputPath.toFile().length();
        String speed = elapsed > 0
                ? "%.1f MB/s".formatted((bytes / 1_000_000.0) / (elapsed / 1000.0))
                : "instant";
        System.out.printf("%nDone: %,d bytes in %d ms (%s)%n", bytes, elapsed, speed);
    }

    // Custom multi-bar display using ANSI escape codes.
    private static class MultiBarDisplay {

        private static final int BAR_WIDTH = 28;

        private final int numChunks;
        private final long[] chunkSizes;
        private final long overallTotal;
        private final boolean showChunkBars;

        private final String unit;
        private final long unitSize;

        private final AtomicLong[] chunkReceived;
        private final AtomicLong overallReceived = new AtomicLong();

        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "progress-renderer");
            t.setDaemon(true);
            return t;
        });

        MultiBarDisplay(int numChunks, long[] chunkSizes, long overallTotal, boolean showChunkBars) {
            this.numChunks = numChunks;
            this.chunkSizes = chunkSizes;
            this.overallTotal = overallTotal;
            this.showChunkBars = showChunkBars;
            this.chunkReceived = new AtomicLong[numChunks];
            for (int i = 0; i < numChunks; i++) chunkReceived[i] = new AtomicLong();

            if (overallTotal >= 1_000_000_000L) {
                unit = "MB"; unitSize = 1_000_000L;
            } else if (overallTotal >= 1_000_000L) {
                unit = "KB"; unitSize = 1_000L;
            } else {
                unit = "B";  unitSize = 1L;
            }

            // Ensure the cursor comes back if the user hits Ctrl+C
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.err.print("\033[?25h");
                System.err.flush();
            }));
        }

        void start() {
            System.err.print("\033[?25l"); // Hide the cursor

            int lines = showChunkBars ? numChunks + 1 : 1;
            for (int i = 0; i < lines; i++) System.err.println();
            scheduler.scheduleAtFixedRate(this::render, 0, 100, TimeUnit.MILLISECONDS);
        }

        void update(int chunkIndex, long bytes) {
            chunkReceived[chunkIndex].addAndGet(bytes);
            overallReceived.addAndGet(bytes);
        }

        private void render() {
            int lines = showChunkBars ? numChunks + 1 : 1;
            StringBuilder sb = new StringBuilder();

            // Move cursor back up to the first bar line
            sb.append("\033[").append(lines).append("A");

            if (showChunkBars) {
                for (int i = 0; i < numChunks; i++) {
                    appendBar(sb, "Chunk %-3d".formatted(i), chunkReceived[i].get(), chunkSizes[i]);
                }
            }

            appendBar(sb, "Overall  ", overallReceived.get(), overallTotal);

            System.err.print(sb);
            System.err.flush();
        }

        void close() {
            scheduler.shutdown();
            render(); // final render
            System.err.print("\033[?25h"); // Show the cursor again
            System.err.println();
        }

        private void appendBar(StringBuilder sb, String label, long current, long total) {
            int pct = total > 0 ? (int) (100L * current / total) : 0;
            int filled = BAR_WIDTH * pct / 100;
            String bar = "=".repeat(filled)
                    + (filled < BAR_WIDTH ? ">" : "=")
                    + " ".repeat(Math.max(0, BAR_WIDTH - filled - 1));

            long dispCurrent = current / unitSize;
            long dispTotal   = total   / unitSize;
            String done = current >= total ? " ✓" : "  ";

            String text = "%-12s %3d%% [%s] %,d / %,d %s%s"
                    .formatted(label, pct, bar, dispCurrent, dispTotal, unit, done);

            // \r goes to start of line, write new text, \033[K clears from cursor to end of line, \n moves down
            sb.append("\r").append(text).append("\033[K\n");
        }
    }

    private static String inferFileName(String url) {
        String path = url.replaceAll("[?#].*", "");
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.isEmpty() ? "downloaded_file" : name;
    }
}
