package com.blue3dge.omc;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

/** Captura o microfone em PCM 16 bits, mono, 48 kHz, em blocos de 20 ms. */
final class Mic {
    static final int RATE = 48000;

    interface Sink {
        void onPcm(byte[] data, int peak);
    }

    volatile float gain = 1;
    private volatile boolean run = true;
    private final Thread thread;

    Mic(boolean voice, Sink sink) {
        thread = new Thread(() -> loop(voice, sink), "mic");
        thread.start();
    }

    @SuppressLint("MissingPermission") // O chamador confere a permissão antes de criar.
    private void loop(boolean voice, Sink sink) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord rec = null;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(voice ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.MIC,
                    RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 7680));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) return;
            rec.startRecording();
            short[] s = new short[960];
            while (run) {
                int n = rec.read(s, 0, s.length);
                if (n <= 0) break;
                byte[] b = new byte[n * 2];
                int peak = 0;
                float g = gain;
                for (int i = 0; i < n; i++) {
                    int v = Math.max(-32768, Math.min(32767, Math.round(s[i] * g)));
                    peak = Math.max(peak, Math.abs(v));
                    b[i * 2] = (byte) v;
                    b[i * 2 + 1] = (byte) (v >> 8);
                }
                sink.onPcm(b, peak);
            }
        } catch (IllegalStateException | IllegalArgumentException | SecurityException e) {
            Log.w("OMC", "microfone", e);
        } finally {
            if (rec != null) rec.release();
        }
    }

    void stop() {
        run = false;
    }
}
