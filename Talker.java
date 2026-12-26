package com.example.camctl;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/** Invia la voce del telefono all'altoparlante della camera (3001 inizio, 3000 dati AAC ADTS 16 kHz, 2998 fine). */
final class Talker extends Thread {
    interface Listener {
        void onTalkReady();
        /** error null = conclusa normalmente. */
        void onTalkEnded(Talker t, String error);
    }

    private static final int RATE = 16000, RATE_INDEX = 8, FRAME_BYTES = 2048;

    private final String ip;
    private final Listener listener;
    private volatile boolean talking = true;
    private volatile Socket socket;

    Talker(String ip, Listener listener) {
        super("talk");
        this.ip = ip;
        this.listener = listener;
    }

    void finish() { talking = false; }

    /** Sblocca il thread se la rete non risponde piu'. */
    void abort() {
        talking = false;
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException e) { }
    }

    @Override public void run() {
        String error = null;
        try (Socket s = new Socket()) {
            socket = s;
            s.connect(new InetSocketAddress(ip, CameraClient.PORT), 3000);
            s.setSoTimeout(4000);
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            out.write(control("3001"));
            CameraClient.Frame r = CameraClient.read(in);
            if (!"1".equals(r.get("RetAudio"))) throw new IOException("la camera non è disponibile (" + r + ")");
            try {
                if (talking) speak(out, in);
            } finally {
                out.write(control("2998"));
            }
        } catch (IOException | RuntimeException e) {
            error = String.valueOf(e.getMessage());
        } finally { socket = null; }
        listener.onTalkEnded(this, error);
    }

    private static byte[] control(String code) {
        return CameraClient.pack("0010", CameraClient.f("Command_Param", code), CameraClient.f("Wait", "1"));
    }

    @SuppressLint("MissingPermission")
    private void speak(OutputStream out, DataInputStream in) throws IOException {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, FRAME_BYTES * 4));
        MediaCodec enc = null;
        try {
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("microfono non disponibile");
            MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", RATE, 1);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 32000);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_BYTES);
            enc = MediaCodec.createEncoderByType("audio/mp4a-latm");
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("microfono occupato");
            listener.onTalkReady();
            byte[] pcm = new byte[FRAME_BYTES];
            long samples = 0;
            while (talking) {
                int n = mic.read(pcm, 0, pcm.length);
                if (n < 0) throw new IOException("errore del microfono " + n);
                int i = enc.dequeueInputBuffer(100000);
                if (i >= 0) {
                    ByteBuffer b = enc.getInputBuffer(i);
                    b.clear();
                    b.put(pcm, 0, n);
                    enc.queueInputBuffer(i, 0, n, samples * 1000000 / RATE, 0);
                    samples += n / 2;
                }
                drain(enc, out);
                while (in.available() > 0) CameraClient.read(in);
            }
            // La camera riproduce con circa un secondo di ritardo: 2998 inviato subito taglierebbe le ultime parole.
            try { Thread.sleep(1200); } catch (InterruptedException e) { }
            drain(enc, out);
        } finally {
            mic.release();
            if (enc != null) enc.release();
        }
    }

    private static void drain(MediaCodec enc, OutputStream out) throws IOException {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        int o;
        while ((o = enc.dequeueOutputBuffer(bi, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (o < 0) continue;
            if (bi.size > 0 && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                byte[] d = new byte[bi.size + 7];
                adtsHeader(d);
                ByteBuffer b = enc.getOutputBuffer(o);
                b.position(bi.offset);
                b.get(d, 7, bi.size);
                out.write(CameraClient.packAudio(d));
            }
            enc.releaseOutputBuffer(o, false);
        }
    }

    /** AAC-LC, 16 kHz, mono. */
    private static void adtsHeader(byte[] d) {
        int n = d.length;
        d[0] = (byte) 0xff;
        d[1] = (byte) 0xf1;
        d[2] = (byte) (1 << 6 | RATE_INDEX << 2);
        d[3] = (byte) (1 << 6 | n >> 11);
        d[4] = (byte) (n >> 3);
        d[5] = (byte) ((n & 7) << 5 | 0x1f);
        d[6] = (byte) 0xfc;
    }
}
