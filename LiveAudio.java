package com.example.camctl;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;

/** Riproduce dal vivo l'audio AAC ADTS della camera, su un thread proprio per non rallentare il video. */
final class LiveAudio extends Thread {
    private static final int[] RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000};

    /** Circa un secondo: se il telefono resta indietro si scarta il vecchio, per non accumulare ritardo. */
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(16);
    private volatile boolean stopped;
    private MediaCodec codec;
    private AudioTrack track;

    LiveAudio() { super("audio"); }

    void add(byte[] d, int off, int len) {
        byte[] p = Arrays.copyOfRange(d, off, off + len);
        if (!queue.offer(p)) { queue.clear(); queue.offer(p); }
    }

    void shutdown() { stopped = true; interrupt(); }

    @Override public void run() {
        try {
            while (!stopped) packet(queue.take());
        } catch (InterruptedException e) {
        } catch (IOException | RuntimeException e) {
            if (!stopped) android.util.Log.i("CamCtl", "Audio dal vivo: " + e);
        } finally {
            if (codec != null) codec.release();
            if (track != null) track.release();
        }
    }

    private void packet(byte[] d) throws IOException {
        int i = 0;
        while (i + 7 <= d.length && Recorder.isAdts(d, i, d.length - i)) {
            int size = (d[i + 3] & 3) << 11 | (d[i + 4] & 0xff) << 3 | (d[i + 5] & 0xff) >> 5;
            int head = (d[i + 1] & 1) == 1 ? 7 : 9;
            if (size <= head || i + size > d.length) return;
            if (codec == null) open(d, i);
            int in = codec.dequeueInputBuffer(50000);
            if (in >= 0) {
                ByteBuffer b = codec.getInputBuffer(in);
                b.clear();
                b.put(d, i + head, size - head);
                codec.queueInputBuffer(in, 0, size - head, 0, 0);
            }
            play();
            i += size;
        }
    }

    private void open(byte[] d, int i) throws IOException {
        int index = d[i + 2] >> 2 & 15, channels = (d[i + 2] & 1) << 2 | d[i + 3] >> 6 & 3;
        if (index >= RATES.length || channels < 1 || channels > 2) throw new IOException("formato audio non previsto");
        MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", RATES[index], channels);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[]{(byte) (2 << 3 | index >> 1), (byte) ((index & 1) << 7 | channels << 3)}));
        codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
        codec.configure(f, null, null, 0);
        codec.start();
    }

    private void play() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        int o;
        while ((o = codec.dequeueOutputBuffer(bi, 10000)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (o < 0) continue;
            if (track == null) openTrack(codec.getOutputFormat());
            if (bi.size > 0) {
                ByteBuffer b = codec.getOutputBuffer(o);
                b.position(bi.offset);
                b.limit(bi.offset + bi.size);
                track.write(b, bi.size, AudioTrack.WRITE_BLOCKING);
            }
            codec.releaseOutputBuffer(o, false);
        }
    }

    private void openTrack(MediaFormat f) {
        int rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int mask = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(min, 8192)).build();
        track.play();
    }
}
