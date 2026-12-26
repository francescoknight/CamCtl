package com.example.camctl;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/** Riceve il video H.264 dalla camera e lo disegna sulla Surface; se cade la connessione ricerca la camera e riprova. */
final class VideoPlayer extends Thread {
    interface Listener {
        /** Chiamata a ogni tentativo: restituisce la camera da usare, o null se non si trova. */
        CameraClient.Found locate(boolean afterFailure);
        void onPlaying(boolean playing);
        void onLog(String s);
        void onRecording(int seconds);
        /** error null = registrazione salvata. */
        void onRecorded(String error);
    }

    private static final int HEADER = 28, HEARTBEAT_MS = 20000;

    private final Context context;
    private final Surface surface;
    private final boolean hd;
    private final Listener listener;
    private volatile boolean stopped;
    private volatile Socket socket;
    private volatile MediaCodec codec;
    private boolean waitKey, playing;
    private volatile boolean wantRecording;
    private Recorder recorder;
    private int recordedSeconds;
    private byte[] adts;
    private volatile boolean listening;
    private LiveAudio live;

    VideoPlayer(Context context, Surface surface, boolean hd, Listener listener) {
        super("video");
        this.context = context;
        this.surface = surface;
        this.hd = hd;
        this.listener = listener;
    }

    /** Ritorna solo quando il decoder non usa piu' la Surface. */
    void shutdown() {
        stopped = true;
        boolean active = socket != null || codec != null;
        closeSocket();
        interrupt();
        if (active) try { join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** La registrazione inizia dal primo fotogramma completo e finisce al fotogramma successivo allo stop. */
    void setRecording(boolean on) { wantRecording = on; }

    /** Riproduce sul telefono l'audio della camera. */
    void setListening(boolean on) { listening = on; }

    /** Fa ripartire subito la connessione, per esempio dopo un cambio di IP. */
    void reconnect() { closeSocket(); }

    private void closeSocket() {
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException e) { }
    }

    @Override public void run() {
        boolean failed = false;
        while (!stopped) {
            CameraClient.Found cam = listener.locate(failed);
            if (cam != null && !stopped) {
                try {
                    stream(cam);
                } catch (Exception e) {
                    if (!stopped) listener.onLog("Video interrotto: " + e);
                }
            }
            endRecording(null);
            releaseCodec();
            stopLive();
            setPlaying(false);
            failed = true;
            if (!stopped) try { Thread.sleep(2000); } catch (InterruptedException e) { }
        }
    }

    private void setPlaying(boolean p) {
        if (p != playing) { playing = p; if (!stopped) listener.onPlaying(p); }
    }

    private void stream(CameraClient.Found cam) throws Exception {
        if (cam.user == null || cam.password == null) throw new IOException("la camera non ha comunicato le credenziali del video");
        String streamId = hd ? "0" : "1";
        try (Socket s = new Socket()) {
            socket = s;
            s.connect(new InetSocketAddress(cam.ip, CameraClient.PORT), 4000);
            s.setSoTimeout(8000);
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
            out.write(CameraClient.pack("2001", CameraClient.f("UserName", cam.user),
                    CameraClient.f("Password", cam.password), CameraClient.f("DeviceSerial", cam.uid)));
            CameraClient.Frame r = CameraClient.read(in);
            if (!r.ok()) throw new IOException("accesso video rifiutato (" + r + ")");
            out.write(CameraClient.pack("0008", CameraClient.f("Command", "Start"),
                    CameraClient.f("Type", "All"), CameraClient.f("StreamID", streamId)));
            waitKey = true;
            long lastBeat = System.currentTimeMillis();
            while (!stopped) {
                r = CameraClient.read(in);
                byte[] d = r.fields.get("Data");
                if (d != null) packets(d);
                if (System.currentTimeMillis() - lastBeat > HEARTBEAT_MS) {
                    lastBeat = System.currentTimeMillis();
                    out.write(CameraClient.pack("2003"));
                }
            }
        } finally { socket = null; }
    }

    /** Intestazione: 7 interi big-endian (keyframe, tipo 1=video 2=audio, byte, fps, tempo in ms, -, -). */
    private void packets(byte[] d) {
        ByteBuffer b = ByteBuffer.wrap(d);
        int i = 0;
        while (i + HEADER <= d.length) {
            boolean key = (b.getInt(i) & 0xff) == 1;
            int type = b.getInt(i + 4), size = b.getInt(i + 8);
            long ms = b.getInt(i + 16) & 0xffffffffL;
            i += HEADER;
            if (size < 0 || i + size > d.length) return;
            if (type == 1) {
                record(d, i, size, key, ms);
                decode(d, i, size, key, ms * 1000);
            } else if (type == 2 && Recorder.isAdts(d, i, size)) {
                listen(d, i, size);
                if (adts == null) adts = java.util.Arrays.copyOfRange(d, i, i + size);
                if (recorder != null) try { recorder.audio(d, i, size, ms); } catch (IOException e) { endRecording(e.getMessage()); }
            }
            i += size;
        }
    }

    private void listen(byte[] d, int off, int len) {
        if (!listening) { stopLive(); return; }
        if (live == null) { live = new LiveAudio(); live.start(); }
        live.add(d, off, len);
    }

    private void stopLive() {
        if (live != null) live.shutdown();
        live = null;
    }

    private void record(byte[] d, int off, int len, boolean key, long ms) {
        if (recorder != null && !wantRecording) endRecording(null);
        if (!wantRecording || (recorder == null && !key)) return;
        try {
            if (recorder == null) {
                recorder = new Recorder(context, d, off, len, ms, hd, adts);
                recordedSeconds = -1;
            }
            recorder.video(d, off, len, key, ms);
            if (recorder.seconds() != recordedSeconds) listener.onRecording(recordedSeconds = recorder.seconds());
        } catch (IOException e) {
            endRecording(e.getMessage());
        }
    }

    private void endRecording(String error) {
        boolean asked = wantRecording;
        wantRecording = false;
        Recorder r = recorder;
        recorder = null;
        if (r != null) {
            boolean saved = r.finish();
            listener.onRecorded(saved ? null : error != null ? error : "file non utilizzabile");
        } else if (asked) listener.onRecorded(error != null ? error : "il video non era attivo");
    }

    private void decode(byte[] d, int off, int len, boolean key, long ptsUs) {
        if (waitKey && !key) return;
        try {
            if (codec == null) {
                MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", hd ? 1920 : 640, hd ? 1080 : 480);
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);
                codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(fmt, surface, null, 0);
                codec.start();
            }
            int in = codec.dequeueInputBuffer(50000);
            if (in < 0) { waitKey = true; drain(); return; }
            waitKey = false;
            ByteBuffer bb = codec.getInputBuffer(in);
            bb.clear();
            bb.put(d, off, len);
            codec.queueInputBuffer(in, 0, len, ptsUs, 0);
            drain();
        } catch (Exception e) {
            if (!stopped) listener.onLog("Decoder riavviato: " + e);
            releaseCodec();
            waitKey = true;
        }
    }

    private void drain() {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        int o;
        while ((o = codec.dequeueOutputBuffer(bi, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (o >= 0) { codec.releaseOutputBuffer(o, true); setPlaying(true); }
        }
    }

    private void releaseCodec() {
        MediaCodec c = codec;
        codec = null;
        if (c == null) return;
        try { c.stop(); } catch (Exception e) { }
        c.release();
    }
}
