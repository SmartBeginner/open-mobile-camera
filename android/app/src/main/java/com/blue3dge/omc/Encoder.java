package com.blue3dge.omc;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Codificador de vídeo por hardware, configurado para baixa latência. */
final class Encoder {
    interface Sink {
        void onConfig(byte[] csd);

        void onFrame(byte[] data, boolean key, long ptsUs);

        void onError();
    }

    final Surface surface;
    private final MediaCodec codec;
    private final HandlerThread thread = new HandlerThread("encoder");
    private volatile boolean released;

    Encoder(String mime, int w, int h, int fps, int bitrate, Sink sink) throws IOException {
        codec = MediaCodec.createEncoderByType(mime);
        thread.start();
        try {
            MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(mime);
            codec.setCallback(new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(MediaCodec c, int i) {
                }

                @Override
                public void onOutputBufferAvailable(MediaCodec c, int i, MediaCodec.BufferInfo info) {
                    if (released) return;
                    try {
                        ByteBuffer b = c.getOutputBuffer(i);
                        if (b != null && info.size > 0) {
                            byte[] d = new byte[info.size];
                            b.position(info.offset);
                            b.get(d);
                            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) sink.onConfig(d);
                            else sink.onFrame(d, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0, info.presentationTimeUs);
                        }
                        c.releaseOutputBuffer(i, false);
                    } catch (IllegalStateException e) {
                        if (!released) Log.w("OMC", "saída do codificador", e);
                    }
                }

                @Override
                public void onError(MediaCodec c, MediaCodec.CodecException e) {
                    Log.e("OMC", "codificador", e);
                    if (!released) sink.onError();
                }

                @Override
                public void onOutputFormatChanged(MediaCodec c, MediaFormat f) {
                }
            }, new Handler(thread.getLooper()));

            MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            f.setInteger(MediaFormat.KEY_LATENCY, 1);
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            if (Build.VERSION.SDK_INT >= 29) f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            if (caps.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
                f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
        } catch (RuntimeException e) {
            codec.release();
            thread.quitSafely();
            throw new IOException(e);
        }
    }

    private void param(String key, int value) {
        try {
            Bundle b = new Bundle();
            b.putInt(key, value);
            codec.setParameters(b);
        } catch (IllegalStateException e) {
            Log.w("OMC", "parâmetro " + key, e);
        }
    }

    void setBitrate(int bps) {
        param(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps);
    }

    void requestKey() {
        param(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
    }

    void release() {
        released = true;
        try {
            codec.stop();
        } catch (IllegalStateException ignored) {
            // Já estava em erro.
        }
        codec.release();
        surface.release();
        thread.quitSafely();
    }
}
