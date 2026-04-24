package jetbrains.filedownloader;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class FileDownloaderTest {

    private HttpServer server;
    private String baseUrl;
    private byte[] fileContent;
    private final List<String> receivedRangeHeaders = Collections.synchronizedList(new ArrayList<>());
    private boolean omitAcceptRanges = false;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        receivedRangeHeaders.clear();
        omitAcceptRanges = false;

        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));

        // Standard success route
        server.createContext("/file", exchange -> {
            String method = exchange.getRequestMethod();
            if ("HEAD".equalsIgnoreCase(method)) {
                if (!omitAcceptRanges) {
                    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                }
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(fileContent.length));
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            } else if ("GET".equalsIgnoreCase(method)) {
                String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
                receivedRangeHeaders.add(rangeHeader);

                byte[] body;
                int status;
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    String range = rangeHeader.substring("bytes=".length());
                    String[] parts = range.split("-");

                    // Note: Casting to int is strictly for the mock server array limits
                    // and keeps the test setup simple. Real files use long.
                    int start = (int) Long.parseLong(parts[0]);
                    int end   = (int) Long.parseLong(parts[1]);

                    body = new byte[end - start + 1];
                    System.arraycopy(fileContent, start, body, 0, body.length);
                    status = 206;
                } else {
                    body = fileContent;
                    status = 200;
                }
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
                exchange.sendResponseHeaders(status, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
                exchange.close();
            }
        });

        // Error route to test 404 handling
        server.createContext("/notfound", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        server.start();
        int port = server.getAddress().getPort();
        baseUrl = "http://localhost:" + port + "/file";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void testDownloadSmallFile() throws Exception {
        fileContent = "Hello, World! This is a small test file.".getBytes();
        Path output = tempDir.resolve("output.txt");

        new FileDownloader().download(baseUrl, output, DownloadConfig.withChunkSize(1024));

        assertArrayEquals(fileContent, Files.readAllBytes(output));
    }

    @Test
    void testDownloadWithMultipleChunks() throws Exception {
        fileContent = new byte[1000];
        new Random(42).nextBytes(fileContent);
        Path output = tempDir.resolve("output.bin");

        int chunkSize = 100;
        new FileDownloader().download(baseUrl, output, new DownloadConfig(chunkSize, 4));

        assertArrayEquals(fileContent, Files.readAllBytes(output));
        assertEquals(10, receivedRangeHeaders.size());
    }

    @Test
    void testChunkCountMatchesExpected() throws Exception {
        fileContent = new byte[250];
        new Random(7).nextBytes(fileContent);
        Path output = tempDir.resolve("output.bin");

        new FileDownloader().download(baseUrl, output, new DownloadConfig(100, 4));

        // 250 bytes / 100 chunk size = 3 chunks (100 + 100 + 50)
        assertEquals(3, receivedRangeHeaders.size());

        // Assert contains instead of sorting alphabetically to prevent brittle tests
        assertTrue(receivedRangeHeaders.contains("bytes=0-99"));
        assertTrue(receivedRangeHeaders.contains("bytes=100-199"));
        assertTrue(receivedRangeHeaders.contains("bytes=200-249"));

        assertArrayEquals(fileContent, Files.readAllBytes(output));
    }

    @Test
    void testSingleByteFile() throws Exception {
        fileContent = new byte[]{42};
        Path output = tempDir.resolve("output.bin");

        new FileDownloader().download(baseUrl, output, DownloadConfig.withChunkSize(1024));

        assertArrayEquals(fileContent, Files.readAllBytes(output));
        assertEquals(1, receivedRangeHeaders.size());
        assertEquals("bytes=0-0", receivedRangeHeaders.get(0));
    }

    @Test
    void testServerNotSupportingRanges() {
        fileContent = "some content".getBytes();
        omitAcceptRanges = true;
        Path output = tempDir.resolve("output.txt");

        assertThrows(IllegalArgumentException.class,
                () -> new FileDownloader().download(baseUrl, output, DownloadConfig.defaults()));
    }

    @Test
    void testInvalidUrl() {
        Path output = tempDir.resolve("output.txt");
        // Tests what happens if the network connection drops/is refused entirely
        assertThrows(Exception.class,
                () -> new FileDownloader().download("http://localhost:1/nonexistent", output, DownloadConfig.defaults()));
    }

    @Test
    void testHttp404NotFound() {
        Path output = tempDir.resolve("output.txt");
        String errorUrl = "http://localhost:" + server.getAddress().getPort() + "/notfound";

        // Tests what happens if the server connects but returns a protocol error
        IOException exception = assertThrows(IOException.class,
                () -> new FileDownloader().download(errorUrl, output, DownloadConfig.defaults()));

        assertTrue(exception.getMessage().contains("HTTP 404"),
                "Exception should mention the 404 status code");
    }

    @Test
    void testExactChunkBoundary() throws Exception {
        fileContent = new byte[200];
        new Random(99).nextBytes(fileContent);
        Path output = tempDir.resolve("output.bin");

        new FileDownloader().download(baseUrl, output, new DownloadConfig(100, 4));

        // exactly 2 chunks, no remainder
        assertEquals(2, receivedRangeHeaders.size());
        assertTrue(receivedRangeHeaders.contains("bytes=0-99"));
        assertTrue(receivedRangeHeaders.contains("bytes=100-199"));

        assertArrayEquals(fileContent, Files.readAllBytes(output));
    }
}