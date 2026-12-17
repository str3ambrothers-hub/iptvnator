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

    PrefetchStream(InputStream src, long maxBytes, long prebufferBytes, long prebufferMs) {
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
