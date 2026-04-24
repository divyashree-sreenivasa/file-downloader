# Parallel File Downloader

A Java command-line tool that downloads files in parallel by splitting them into chunks and fetching each chunk concurrently.

---

## How to Run

### Prerequisites
- Java 17+
- Gradle (wrapper included)

### Download from the internet

```bash
./gradlew run --args='https://ftp.halifax.rwth-aachen.de/ubuntu-releases/24.04/ubuntu-24.04.3-live-server-amd64.iso -c 500000000'
```

### Download from a local Apache server (Docker)

Start a local HTTP server pointing at a directory you own:

```bash
docker run --rm -p 8080:80 -v /your/local/folder:/usr/local/apache2/htdocs/ httpd:latest
```

Then run:

```bash
./gradlew run --args='http://localhost:8080/myfile.zip'
```

### All options

```
Usage: ./gradlew run --args='<url> [options]'

Options:
  -o, --output <file>        Output file name (default: inferred from URL)
  -c, --chunk-size <bytes>   Chunk size in bytes (default: 4194304 = 4 MB)
  -t, --threads <n>          Number of parallel threads (default: CPU core count)
```

**Examples:**

```bash
# Custom chunk size only — no need to specify output file
./gradlew run --args='http://localhost:8080/file.zip --chunk-size 1048576'

# Custom output file name
./gradlew run --args='http://localhost:8080/file.zip -o mydownload.zip'

# Everything custom
./gradlew run --args='http://localhost:8080/file.zip -o out.zip --chunk-size 2097152 --threads 4'
```

### Run the tests

```bash
./gradlew test
```

---

## How It Works

The key idea is HTTP range requests. Most web servers (Apache, Nginx, S3, CDNs) support a `Range` header that lets you ask for a specific slice of a file:

```
GET /file.zip HTTP/1.1
Range: bytes=0-4194303
```

The server responds with `206 Partial Content` and just those bytes. This project uses that to fetch several slices simultaneously, each on its own TCP connection.

### Architecture

```
Main
 └── FileDownloader
      ├── HEAD request → getFileSize()        // verify range support + get file size
      ├── FileChannel.truncate(fileSize)       // pre-allocate output file
      ├── ExecutorService (thread pool)
      │    ├── CompletableFuture → downloadAndWrite(chunk 0) ─┐
      │    ├── CompletableFuture → downloadAndWrite(chunk 1)  ├─ each writes directly
      │    └── CompletableFuture → downloadAndWrite(chunk N) ─┘  to its byte offset
      └── allOf().join()                       // wait for all chunks
```

Each chunk streams buffer-by-buffer from the network directly to disk via `FileChannel.write(buffer, position)` — the full chunk is never held in memory at once.

### Key classes

| Class | Responsibility |
|---|---|
| `FileDownloader` | Orchestrates the download: HEAD check, pre-allocation, parallelism, direct writes |
| `DownloadConfig` | Immutable config record: chunk size and thread count with validation |
| `ProgressListener` | Functional interface — callback fired as bytes stream in per chunk |
| `Main` | CLI argument parsing and terminal progress rendering |
| `MultiBarDisplay` | Custom ANSI progress renderer — one bar per chunk plus an overall bar |

---

## Design Decisions & Tradeoffs

Here are the main design choices I made while building this, and what I learned from them.

**1. Forcing HTTP/1.1 instead of HTTP/2**
Java's default HTTP client uses HTTP/2. HTTP/2 groups all concurrent requests into a single connection (multiplexing). This creates a bottleneck and ruins the parallel download speed. I forced HTTP/1.1 so each chunk gets its own independent TCP connection.
* **The tradeoff:** We open more network connections and create slightly more overhead, but it actually maxes out the bandwidth for large files.

**2. Writing directly to disk instead of merging at the end**
At first, I saved all downloaded chunks in memory and merged them into a file when finished. This was a bad idea because downloading a large file takes up too much RAM. I switched to using `FileChannel` to pre-allocate an empty file of the final size, letting each thread write its data directly to the correct spot on disk.
* **The tradeoff:** The output file instantly takes up the full size on your hard drive, even if the download eventually fails (though I added a catch block to clean it up).

**3. Building a custom ANSI progress bar**
The test task didn't ask for a UI, but I wanted to visually show the chunks downloading. I tried a progress bar library, but it glitched when handling multiple threads at once. Instead, I used raw ANSI escape codes to build a simple render loop that redraws the terminal lines every 100ms.
* **The tradeoff:** I had to manage the terminal state myself, like writing a shutdown hook to restore the user's cursor if they cancel the app with `Ctrl+C`.

**4. Streaming bytes to prevent out-of-memory crashes**
Instead of downloading an entire chunk (e.g., 500MB) into memory and then saving it, I wrote a custom `BodySubscriber`. It catches tiny network buffers as they arrive and streams them directly into the `FileChannel`. This keeps the app's RAM usage nearly flat, no matter how massive the chunk size is.
* **The tradeoff:** I had to write custom reactive stream logic to handle backpressure (`request(1)`) instead of using Java's simple, built-in download methods, which added a bit of complexity to the code.

**5. Disabling Gradle's default UI**
Gradle has its own animated loading bar at the bottom of the terminal. This caused my custom progress bars to glitch on the screen. I added `org.gradle.console=plain` to turn off Gradle's UI so my app has the terminal completely to itself.
* **The tradeoff:** The user doesn't see the normal Gradle build progress before the application starts running.