package com.example.camctl;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Salva H.264 + AAC della camera in un MP4 in Movies/CamCtl, senza ricomprimere. Va usato da un solo thread. */
final class Recorder {
    private static final int ADTS_HEADER = 7;

    private final ContentResolver resolver;
    private final Uri uri;
    private ParcelFileDescriptor file;
    private MediaMuxer muxer;
    private final int videoTrack;
    private int audioTrack = -1;
    private final long startMs;
    private long lastVideoUs = -1, lastAudioUs = -1;

    static String fileName(String ext) {
        return "CamCtl_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date()) + ext;
    }

    /** key deve essere un keyframe completo di SPS e PPS; adts e' un pacchetto audio qualsiasi, o null se non c'e' audio. */
    Recorder(Context c, byte[] d, int off, int len, long ms, boolean hd, byte[] adts) throws IOException {
        resolver = c.getContentResolver();
        startMs = ms;
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, fileName(".mp4"));
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CamCtl");
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("archivio non disponibile");
        try {
            file = resolver.openFileDescriptor(uri, "rw");
            muxer = new MediaMuxer(file.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaFormat vf = MediaFormat.createVideoFormat("video/avc", hd ? 1920 : 640, hd ? 1080 : 480);
            vf.setByteBuffer("csd-0", nal(d, off, len, 7));
            vf.setByteBuffer("csd-1", nal(d, off, len, 8));
            videoTrack = muxer.addTrack(vf);
            if (adts != null) audioTrack = muxer.addTrack(audioFormat(adts));
            muxer.start();
        } catch (IOException | RuntimeException e) {
            discard();
            throw new IOException("registrazione non avviata: " + e.getMessage(), e);
        }
    }

    private static MediaFormat audioFormat(byte[] a) {
        int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
        int object = ((a[2] >> 6) & 3) + 1, rate = (a[2] >> 2) & 15, ch = ((a[2] & 1) << 2) | ((a[3] >> 6) & 3);
        MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", rates[rate], ch);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[]{(byte) (object << 3 | rate >> 1), (byte) ((rate & 1) << 7 | ch << 3)}));
        return f;
    }

    static boolean isAdts(byte[] d, int off, int len) {
        return len > ADTS_HEADER && (d[off] & 0xff) == 0xff && (d[off + 1] & 0xf6) == 0xf0 && ((d[off + 2] >> 2) & 15) < 13;
    }

    /** Posizione del prossimo start code 00 00 01, oppure end. */
    private static int startCode(byte[] d, int from, int end) {
        for (int i = from; i + 3 < end; i++) if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
        return end;
    }

    private static ByteBuffer nal(byte[] d, int off, int len, int type) throws IOException {
        int end = off + len;
        for (int i = startCode(d, off, end); i < end; ) {
            int next = startCode(d, i + 3, end);
            if ((d[i + 3] & 31) == type) {
                int stop = next;
                while (stop > i + 4 && d[stop - 1] == 0) stop--;
                ByteBuffer b = ByteBuffer.allocate(stop - i + 1);
                b.put((byte) 0).put(d, i, stop - i).flip();
                return b;
            }
            i = next;
        }
        throw new IOException("intestazione video mancante");
    }

    int seconds() { return (int) (Math.max(0, lastVideoUs) / 1000000); }

    void video(byte[] d, int off, int len, boolean key, long ms) throws IOException {
        long us = (ms - startMs) * 1000;
        if (us < 0 || us - Math.max(0, lastVideoUs) > 30000000L) throw new IOException("orologio della camera cambiato");
        lastVideoUs = Math.max(us, lastVideoUs + 1);
        write(videoTrack, d, off, len, lastVideoUs, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
    }

    void audio(byte[] d, int off, int len, long ms) throws IOException {
        long us = (ms - startMs) * 1000;
        if (audioTrack < 0 || us < 0 || !isAdts(d, off, len)) return;
        lastAudioUs = Math.max(us, lastAudioUs + 1);
        write(audioTrack, d, off + ADTS_HEADER, len - ADTS_HEADER, lastAudioUs, MediaCodec.BUFFER_FLAG_KEY_FRAME);
    }

    private void write(int track, byte[] d, int off, int len, long us, int flags) throws IOException {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        bi.set(off, len, us, flags);
        try {
            muxer.writeSampleData(track, ByteBuffer.wrap(d), bi);
        } catch (RuntimeException e) {
            throw new IOException("scrittura non riuscita (memoria piena?)", e);
        }
    }

    /** Chiude il file e lo rende visibile in galleria. Restituisce false se non e' utilizzabile. */
    boolean finish() {
        boolean ok = lastVideoUs >= 0;
        try { muxer.stop(); } catch (RuntimeException e) { ok = false; }
        if (!ok) { discard(); return false; }
        close();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.IS_PENDING, 0);
        resolver.update(uri, v, null, null);
        return true;
    }

    private void close() {
        if (muxer != null) try { muxer.release(); } catch (RuntimeException e) { }
        muxer = null;
        if (file != null) try { file.close(); } catch (IOException e) { }
        file = null;
    }

    private void discard() {
        close();
        resolver.delete(uri, null, null);
    }
}
