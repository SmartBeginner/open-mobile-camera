package com.blue3dge.omc;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.graphics.Rect;
import android.util.Log;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.face.FaceLandmark;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Detecção de rosto e recorte da pessoa, sempre no próprio aparelho. */
final class FaceAi {
    /** Posições normalizadas (0..1), y para baixo; tamanhos em fração da altura do quadro. */
    static final class FaceInfo {
        float cx, cy, radius;
        float lx, ly, rx, ry;
        float eyeDist, roll;
    }

    static final class Result {
        List<FaceInfo> faces = new ArrayList<>();
        ByteBuffer mask;
        int maskW, maskH;
        /** Recorte em uso quando a imagem foi capturada; permite voltar às coordenadas da cena. */
        float[] crop;
    }

    interface Callback {
        void onResult(Result r);
    }

    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private FaceDetector faces;
    private Segmenter segmenter;

    boolean idle() {
        return !busy.get();
    }

    void submit(Bitmap bmp, boolean wantFaces, boolean wantMask, float[] crop, Callback cb) {
        if (!busy.compareAndSet(false, true)) return;
        exec.execute(() -> {
            try {
                cb.onResult(run(bmp, wantFaces, wantMask, crop));
            } catch (Exception e) {
                Log.w("OMC", "IA falhou", e);
            } finally {
                busy.set(false);
            }
        });
    }

    private Result run(Bitmap bmp, boolean wantFaces, boolean wantMask, float[] crop) throws Exception {
        Result r = new Result();
        r.crop = crop;
        InputImage img = InputImage.fromBitmap(bmp, 0);
        float w = bmp.getWidth(), h = bmp.getHeight();
        if (wantFaces) {
            if (faces == null) faces = FaceDetection.getClient(new FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                    .setMinFaceSize(0.08f).build());
            for (Face f : Tasks.await(faces.process(img))) {
                FaceLandmark a = f.getLandmark(FaceLandmark.LEFT_EYE), b = f.getLandmark(FaceLandmark.RIGHT_EYE);
                Rect box = f.getBoundingBox();
                FaceInfo i = new FaceInfo();
                i.cx = box.exactCenterX() / w;
                i.cy = box.exactCenterY() / h;
                i.radius = Math.max(box.width(), box.height()) / 2f / h;
                PointF l, q;
                if (a != null && b != null) {
                    l = a.getPosition();
                    q = b.getPosition();
                    if (l.x > q.x) {
                        PointF t = l;
                        l = q;
                        q = t;
                    }
                } else {
                    // Rosto de perfil: estima os olhos pela caixa para o efeito não sumir.
                    l = new PointF(box.left + box.width() * 0.3f, box.top + box.height() * 0.4f);
                    q = new PointF(box.left + box.width() * 0.7f, box.top + box.height() * 0.4f);
                }
                i.lx = l.x / w;
                i.ly = l.y / h;
                i.rx = q.x / w;
                i.ry = q.y / h;
                // De lado, a distância entre os olhos encolhe; a caixa evita acessório minúsculo.
                i.eyeDist = Math.max((float) Math.hypot(q.x - l.x, q.y - l.y), box.width() * 0.34f) / h;
                i.roll = (float) Math.atan2(q.y - l.y, q.x - l.x);
                r.faces.add(i);
            }
            r.faces.sort((x, y) -> Float.compare(y.radius, x.radius));
        }
        if (wantMask) {
            if (segmenter == null) segmenter = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build());
            SegmentationMask m = Tasks.await(segmenter.process(img));
            ByteBuffer src = m.getBuffer();
            src.rewind();
            int n = m.getWidth() * m.getHeight();
            ByteBuffer dst = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
            for (int i = 0; i < n; i++) dst.put((byte) Math.max(0, Math.min(255, (int) (src.getFloat() * 255))));
            dst.rewind();
            r.mask = dst;
            r.maskW = m.getWidth();
            r.maskH = m.getHeight();
        }
        return r;
    }
}
