package org.tvshell.iptvnator.server;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;

/**
 * Reads a stream on its own thread into a memory buffer (up to {@code maxBytes}) and hands it out from there, so a
 * source that delivers in bursts (a converter, a slow provider) reaches the TV as a steady flow. The first read
 * waits until {@code prebufferBytes} are ready, the source has ended, or {@code prebufferMs} have passed.
 * Plain Java, no Android classes.
 */
final class PrefetchStream extends InputStream {
    private final InputStream src;
    private final long maxBytes;
    private final long prebufferBytes;
    private final long prebufferMs;
    private final ArrayDeque<byte[]> chunks = new ArrayDeque<byte[]>();
    private long buffered;
    private boolean ended;
    private boolean closed;
    private IOException failure;
    private boolean released;
    private byte[] current;
    private int pos;
    private final long created = System.currentTimeMillis();
    private final boolean nullFill;
    private long firstChunkAt;
    private volatile long realStartedMs = -1;

    /** Milliseconds from creation until the first real byte was handed out (-1 while still filling with null packets). */
    long realStartedMs() { return realStartedMs; }

    PrefetchStream(InputStream src, long maxBytes, long prebufferBytes, long prebufferMs) {
        this(src, maxBytes, prebufferBytes, prebufferMs, false);
    }

    /**
     * @param nullFill an MPEG-TS stream: until real data is ready, hand out MPEG-TS null packets (PID 0x1FFF, which every
     *                 player ignores) at ~0.7 Mbit/s so the TV does not give up while the converter is starting.
     */
    PrefetchStream(InputStream src, long maxBytes, long prebufferBytes, long prebufferMs, boolean nullFill) {
        this.nullFill = nullFill;
        this.src = src;
        this.maxBytes = maxBytes;
        this.prebufferBytes = prebufferBytes;
        this.prebufferMs = prebufferMs;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { fill(); }
        }, "prefetch");
        t.setDaemon(true);
        t.start();
    }

    private void fill() {
        byte[] buf = new byte[32 * 1024];
        try {
            while (true) {
                int n = src.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                byte[] copy = new byte[n];
                System.arraycopy(buf, 0, copy, 0, n);
                synchronized (this) {
                    while (!closed && buffered >= maxBytes) wait(500);
                    if (closed) return;
                    if (firstChunkAt == 0) firstChunkAt = System.currentTimeMillis();
                    chunks.add(copy);
                    buffered += n;
                    notifyAll();
                }
            }
        } catch (IOException e) {
            synchronized (this) { failure = e; }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                ended = true;
                notifyAll();
            }
        }
    }

    /**
     * Waits until {@code minBytes} are buffered, the source ended, or 3 s passed since the first byte arrived (a slow
     * converter), at most {@code timeoutMs}. @return true when there is film data to send.
     */
    synchronized boolean awaitData(long timeoutMs, long minBytes) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (!closed && !ended && buffered < minBytes) {
            long now = System.currentTimeMillis();
            if (firstChunkAt != 0 && now - firstChunkAt >= 3000) break;
            long left = end - now;
            if (left <= 0) break;
            try { wait(Math.min(left, 250)); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return buffered > 0;
    }

    /** Bytes waiting in the buffer (for status messages). */
    synchronized long buffered() { return buffered; }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        synchronized (this) {
            if (nullFill && !released) {
                // Real data is released after prebufferBytes, or prebufferMs after the first real byte arrived.
                while (!closed && !ended) {
                    boolean ready = buffered >= prebufferBytes
                            || (firstChunkAt != 0 && System.currentTimeMillis() - firstChunkAt >= prebufferMs);
                    if (ready) break;
                    try { wait(15); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                    boolean readyNow = buffered >= prebufferBytes
                            || (firstChunkAt != 0 && System.currentTimeMillis() - firstChunkAt >= prebufferMs);
                    if (!readyNow && !ended && !closed) {
                        int n = Math.min(len, 7 * 188) / 188 * 188;
                        if (n == 0) n = Math.min(len, 188);
                        for (int i = 0; i < n; i++) {
                            int k = i % 188;
                            b[off + i] = (byte) (k == 0 ? 0x47 : k == 1 ? 0x1F : k == 2 ? 0xFF : k == 3 ? 0x10 : 0xFF);
                        }
                        return n;
                    }
                }
                released = true;
            }
            if (!released) {
                long deadline = created + prebufferMs;
                while (!closed && !ended && buffered < prebufferBytes) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    try { wait(left); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                }
                released = true;
            }
            while (current == null || pos >= current.length) {
                current = null;
                if (!chunks.isEmpty()) {
                    current = chunks.poll();
                    buffered -= current.length;
                    pos = 0;
                    notifyAll();
                } else if (ended || closed) {
                    if (failure != null && !closed) throw failure;
                    return -1;
                } else {
                    try { wait(1000); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                }
            }
            int n = Math.min(len, current.length - pos);
            System.arraycopy(current, pos, b, off, n);
            pos += n;
            if (realStartedMs < 0) realStartedMs = System.currentTimeMillis() - created;
            return n;
        }
    }

    @Override public void close() throws IOException {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        src.close();
    }
}
