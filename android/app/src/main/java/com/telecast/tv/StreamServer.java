package com.telecast.tv;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loopback HTTP server so an external player (VLC, MX) can *stream* a
 * Telegram file instead of waiting for a full download. The bytes still come
 * from gramjs in the WebView: each range is asked for through the Requester
 * (a plugin event) and answered with reply(). This is the native twin of
 * public/tg-sw.js, which does the same job for the in-app <video>.
 *
 * URL shape: http://127.0.0.1:<port>/<token>/<streamId>/<filename>
 * The random token is there because every app on the device can reach
 * localhost; the filename is there so the player can sniff the container.
 */
final class StreamServer {
    interface Requester { void request(int reqId, String streamId, long offset, int length); }

    static final class Chunk { byte[] data = new byte[0]; long size; String mime; String error; }

    private static final int CHUNK = 512 * 1024; // gramjs caps upload.getFile at 512 KB
    private static final int INFLIGHT = 4;        // same window as tg-sw.js
    private static final long TIMEOUT_S = 60;
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");

    final String token = UUID.randomUUID().toString().replace("-", "");
    private final Requester requester;
    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final ConcurrentHashMap<Integer, CompletableFuture<Chunk>> pending = new ConcurrentHashMap<>();

    StreamServer(Requester requester) throws IOException {
        this.requester = requester;
        server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::acceptLoop, "tg-stream-server");
        t.setDaemon(true);
        t.start();
    }

    int port() { return server.getLocalPort(); }

    /** Called from the plugin when JS answers a request. Late answers are dropped. */
    void reply(int reqId, Chunk c) {
        CompletableFuture<Chunk> f = pending.remove(reqId);
        if (f != null) f.complete(c);
    }

    private CompletableFuture<Chunk> ask(String streamId, long offset, int length) {
        int id = nextId.getAndIncrement();
        CompletableFuture<Chunk> f = new CompletableFuture<>();
        pending.put(id, f);
        requester.request(id, streamId, offset, length);
        return f;
    }

    private Chunk await(CompletableFuture<Chunk> f) throws IOException {
        try {
            Chunk c = f.get(TIMEOUT_S, TimeUnit.SECONDS);
            if (c.error != null) throw new IOException(c.error);
            return c;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        } finally {
            pending.values().remove(f);
        }
    }

    private void acceptLoop() {
        while (true) {
            try {
                Socket s = server.accept();
                pool.execute(() -> serve(s));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket socket) {
        ArrayDeque<CompletableFuture<Chunk>> queue = new ArrayDeque<>();
        try (Socket s = socket) {
            s.setSoTimeout(30_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            OutputStream out = s.getOutputStream();

            String[] req = String.valueOf(in.readLine()).split(" ");
            String range = null;
            for (String h; (h = in.readLine()) != null && !h.isEmpty(); ) {
                if (h.regionMatches(true, 0, "Range:", 0, 6)) range = h.substring(6).trim();
            }
            String[] seg = req.length > 1 ? req[1].split("/") : new String[0];
            if (seg.length < 3 || !token.equals(seg[1])) {
                head(out, "404 Not Found", "Content-Length: 0\r\n");
                return;
            }
            boolean isHead = "HEAD".equals(req[0]);
            String streamId = seg[2];

            Chunk meta = await(ask(streamId, -1, 0));
            long size = meta.size;
            long start = 0, end = size - 1;
            boolean partial = false;
            Matcher m = range == null ? null : RANGE.matcher(range);
            if (m != null && m.matches() && !(m.group(1).isEmpty() && m.group(2).isEmpty())) {
                partial = true;
                if (m.group(1).isEmpty()) {          // "bytes=-N": the last N bytes
                    start = Math.max(0, size - Long.parseLong(m.group(2)));
                } else {
                    start = Long.parseLong(m.group(1));
                    if (!m.group(2).isEmpty()) end = Math.min(end, Long.parseLong(m.group(2)));
                }
                if (start >= size || start > end) {
                    head(out, "416 Range Not Satisfiable", "Content-Range: bytes */" + size + "\r\nContent-Length: 0\r\n");
                    return;
                }
            }

            head(out, partial ? "206 Partial Content" : "200 OK",
                "Content-Type: " + (meta.mime != null ? meta.mime : "video/mp4") + "\r\n"
                    + "Content-Length: " + (end - start + 1) + "\r\n"
                    + "Accept-Ranges: bytes\r\n"
                    + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + size + "\r\n" : ""));
            if (isHead) return;

            // Keep INFLIGHT chunks requested ahead, write them in order. A failed
            // write (player seeked or closed) throws out of here and stops it all.
            long pos = start;
            while (pos <= end || !queue.isEmpty()) {
                while (queue.size() < INFLIGHT && pos <= end) {
                    // End each chunk on a CHUNK boundary: an unaligned 512 KB range
                    // makes fetchRange pull a 1 MB block, doubling the download.
                    int want = (int) Math.min(CHUNK - pos % CHUNK, end - pos + 1);
                    queue.add(ask(streamId, pos, want));
                    pos += want;
                }
                Chunk c = await(queue.poll());
                if (c.data.length == 0) break;
                out.write(c.data);
            }
            out.flush();
        } catch (IOException ignored) {
            // Player hung up or a chunk failed; the player will retry with a new range.
        } finally {
            for (CompletableFuture<Chunk> f : queue) pending.values().remove(f);
        }
    }

    private static void head(OutputStream out, String status, String headers) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\n" + headers + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }
}
