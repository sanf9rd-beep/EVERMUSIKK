package musik;

import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import javazoom.jl.decoder.*;
import java.io.*;
import java.util.concurrent.*;

/** Stream MP3 dari internet ke voice chat, hanya lewat memori. */
class Song {
    private final BlockingQueue<short[]> queue = new ArrayBlockingQueue<>(500); // ~10 detik
    private volatile boolean stopped, done;
    private volatile InputStream stream;
    private volatile int frames; // tiap frame = 20 ms
    private AudioPlayer audio;
    private OpusEncoder encoder;

    synchronized void start(AudioPlayer a, OpusEncoder e) {
        audio = a;
        encoder = e;
        a.startPlaying();
    }

    /** Dipanggil voice chat tiap 20 ms; null berarti lagu selesai. */
    short[] next() {
        if (stopped) return null;
        short[] f = queue.poll();
        if (f != null) { frames++; return f; }
        return done ? null : new short[960];
    }

    int seconds() { return frames / 50; }

    void decode(InputStream in) {
        stream = in;
        try (InputStream src = new BufferedInputStream(in, 65536)) {
            Bitstream bits = new Bitstream(src);
            Decoder decoder = new Decoder();
            short[] frame = new short[960];
            int filled = 0;
            double pos = 0;
            Header h;
            while (!stopped && (h = bits.readFrame()) != null) {
                SampleBuffer s = (SampleBuffer) decoder.decodeFrame(h, bits);
                int ch = s.getChannelCount();
                int len = s.getBufferLength() / ch;
                double step = s.getSampleFrequency() / 48000.0;
                short[] pcm = s.getBuffer();
                for (; pos < len; pos += step) { // jadikan mono 48 kHz
                    int i = (int) pos * ch;
                    frame[filled++] = (short) ((pcm[i] + pcm[i + ch - 1]) / 2);
                    if (filled == 960) {
                        while (!stopped && !queue.offer(frame, 100, TimeUnit.MILLISECONDS)) {}
                        frame = new short[960];
                        filled = 0;
                    }
                }
                pos -= len;
                bits.closeFrame();
            }
        } catch (Exception ex) {
            if (!stopped) ex.printStackTrace();
        } finally {
            done = true;
        }
    }

    synchronized void stop() {
        stopped = true;
        queue.clear();
        if (audio != null) audio.stopPlaying();
        if (encoder != null) encoder.close();
        audio = null;
        encoder = null;
        try { if (stream != null) stream.close(); } catch (IOException ignored) {}
    }
}
