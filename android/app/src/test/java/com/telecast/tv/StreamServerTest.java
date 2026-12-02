package com.telecast.tv;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/** Range handling of the loopback server against a fake 2 MB "Telegram" file. */
public class StreamServerTest {
    private static final int SIZE = 2 * 1024 * 1024 + 123;
    private static final byte[] FILE = new byte[SIZE];
    static { for (int i = 0; i < SIZE; i++) FILE[i] = (byte) (i * 31); }

    private final List<Long> asked = new CopyOnWriteArrayList<>();

    private StreamServer start() throws Exception {
        AtomicReference<StreamServer> ref = new AtomicReference<>();
        // Answer asynchronously and out of order, like the JS side does.
        ref.set(new StreamServer((id, sid, off, len) -> new Thread(() -> {
            StreamServer.Chunk c = new StreamServer.Chunk();
            if (off != -1) asked.add(off);
            if (off == -1) { c.size = SIZE; c.mime = "video/x-matroska"; }
            else c.data = Arrays.copyOfRange(FILE, (int) off, (int) off + len);
            try { Thread.sleep((long) (Math.random() * 20)); } catch (InterruptedException ignored) { }
            ref.get().reply(id, c);
        }).start()));
        return ref.get();
    }

    private static String[] get(StreamServer s, String path, String range) throws Exception {
        try (Socket sock = new Socket("127.0.0.1", s.port())) {
            OutputStream out = sock.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: x\r\n" + (range != null ? "Range: " + range + "\r\n" : "") + "\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
            InputStream in = sock.getInputStream();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
            String raw = all.toString("ISO-8859-1");
            int split = raw.indexOf("\r\n\r\n");
            return new String[] { raw.substring(0, split), raw.substring(split + 4) };
        }
    }

    private static byte[] bytes(String body) { return body.getBytes(StandardCharsets.ISO_8859_1); }

    @Test
    public void servesRanges() throws Exception {
        StreamServer s = start();
        String base = "/" + s.token + "/doc-1/movie.mkv";

        String[] full = get(s, base, null);
        assertTrue(full[0], full[0].startsWith("HTTP/1.1 200"));
        assertArrayEquals(FILE, bytes(full[1]));

        asked.clear();
        String[] mid = get(s, base, "bytes=1000000-");
        // First chunk runs to the next 512 KB boundary; the rest start on one.
        assertEquals(1000000L, (long) asked.get(0));
        for (long off : asked.subList(1, asked.size())) assertEquals(0, off % (512 * 1024));
        assertTrue(mid[0], mid[0].contains("Content-Range: bytes 1000000-" + (SIZE - 1) + "/" + SIZE));
        assertArrayEquals(Arrays.copyOfRange(FILE, 1000000, SIZE), bytes(mid[1]));

        String[] head = get(s, base, "bytes=0-99");
        assertArrayEquals(Arrays.copyOfRange(FILE, 0, 100), bytes(head[1]));

        String[] tail = get(s, base, "bytes=-100");
        assertArrayEquals(Arrays.copyOfRange(FILE, SIZE - 100, SIZE), bytes(tail[1]));

        assertTrue(get(s, base, "bytes=" + SIZE + "-")[0].startsWith("HTTP/1.1 416"));
        assertTrue(get(s, "/wrongtoken/doc-1/movie.mkv", null)[0].startsWith("HTTP/1.1 404"));
    }
}
