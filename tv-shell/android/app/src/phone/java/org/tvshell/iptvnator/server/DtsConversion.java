package org.tvshell.iptvnator.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;

/**
 * One running conversion: the film (a plain http:// address FFmpeg opens itself, or a stream the phone reads) goes through
 * {@link DtsNative#convert} on its own thread and comes out as an MKV stream with Dolby Digital sound that is read
 * from {@link #output()}. Plain Java apart from the native library.
 */
final class DtsConversion {
    private static final String AGENT = DtsConverter.AGENT;

    private final long job;
    private final InputStream source;
    private final PipedInputStream pipeIn;
    private final PipedOutputStream pipeOut;
    private final Object lock = new Object();
    private boolean jobAlive = true;
    private String finalSummary = "";
    private String finalMessage = "";
    private volatile int result = Integer.MIN_VALUE;

    /**
     * @param url    a plain http:// address FFmpeg opens itself, or null
     * @param source the stream to read when {@code url} is null (closed by {@link #cancel})
     * @param startMs where in the film to start (only with {@code url}), 0 for the beginning
     */
    DtsConversion(final String url, final InputStream source, final int channels, final long startMs) throws IOException {
        job = DtsNative.create();
        if (job == 0) throw new IOException("out of memory");
        this.source = source;
        pipeIn = new PipedInputStream(256 * 1024);
        pipeOut = new PipedOutputStream(pipeIn);
        // flush after every write: a piped stream otherwise wakes its reader only once a second
        final OutputStream sink = new OutputStream() {
            @Override public void write(int b) throws IOException { pipeOut.write(b); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                pipeOut.write(b, off, len);
                pipeOut.flush();
            }
        };
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                int r = -1;
                try {
                    r = DtsNative.convert(job, url, AGENT, url == null ? source : null, sink, channels, startMs);
                } catch (Throwable e) {
                    synchronized (lock) { finalMessage = "converter crashed: " + e.getClass().getSimpleName(); }
                } finally {
                    synchronized (lock) {
                        if (finalMessage.isEmpty()) finalMessage = DtsNative.message(job);
                        finalSummary = DtsNative.summary(job);
                        jobAlive = false;
                        DtsNative.destroy(job);
                    }
                    result = r;
                    try { pipeOut.close(); } catch (IOException ignored) { }
                }
            }
        }, "dts-convert");
        t.setDaemon(true);
        t.start();
    }

    /** The converted MKV stream. */
    InputStream output() { return pipeIn; }

    /** What is being sent, for example "video h264 1920x1080, audio ac3 48000 Hz stereo" (empty until known). */
    String summary() {
        synchronized (lock) { return jobAlive ? DtsNative.summary(job) : finalSummary; }
    }

    /** The last warning or error text of the converter (no web addresses), empty if none. */
    String lastError() {
        synchronized (lock) { return jobAlive ? DtsNative.message(job) : finalMessage; }
    }

    /** Stops the conversion and frees everything; safe to call more than once and from any thread. */
    void cancel() {
        synchronized (lock) { if (jobAlive) DtsNative.cancel(job); }
        try { pipeIn.close(); } catch (IOException ignored) { }
        if (source != null) {
            try { source.close(); } catch (IOException ignored) { }
        }
    }
}
