package com.blue3dge.omc;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/** Acessórios desenhados em código, presos aos olhos detectados. */
final class Stickers {
    static final String[] NAMES = {"Nenhum", "Óculos escuros", "Orelhas de gato", "Coroa", "Chapéu de festa",
            "Bigode", "Nariz de palhaço", "Óculos de coração", "Chifres", "Auréola", "Gorro de Natal"};

    /** Centro (x, y para baixo) e lado do quadrado, em distâncias entre os olhos. */
    static final float[][] PLACE = {null, {0, 0.05f, 2.7f}, {0, -0.35f, 4.4f}, {0, -1.95f, 2.9f}, {0, -2.55f, 3.0f},
            {0, 1.0f, 1.9f}, {0, 0.62f, 0.95f}, {0, 0.05f, 2.9f}, {0, -1.75f, 3.3f}, {0, -2.0f, 2.8f}, {0.15f, -1.95f, 3.8f}};

    private Stickers() {
    }

    static Bitmap draw(int id) {
        Bitmap b = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path q = new Path();
        switch (id) {
            case 1:
                p.setColor(Color.rgb(18, 18, 22));
                c.drawRoundRect(new RectF(40, 180, 240, 330), 60, 60, p);
                c.drawRoundRect(new RectF(272, 180, 472, 330), 60, 60, p);
                c.drawRect(20, 190, 492, 214, p);
                p.setColor(Color.argb(90, 255, 255, 255));
                q.moveTo(80, 220); q.lineTo(130, 220); q.lineTo(90, 300); q.lineTo(65, 280); q.close();
                q.moveTo(312, 220); q.lineTo(362, 220); q.lineTo(322, 300); q.lineTo(297, 280); q.close();
                c.drawPath(q, p);
                break;
            case 2:
                for (int s = -1; s <= 1; s += 2) {
                    p.setColor(Color.rgb(45, 42, 48));
                    tri(c, p, 256 + s * 195, 10, 256 + s * 60, 90, 256 + s * 190, 165);
                    p.setColor(Color.rgb(240, 150, 170));
                    tri(c, p, 256 + s * 180, 45, 256 + s * 95, 95, 256 + s * 178, 140);
                    p.setColor(Color.rgb(250, 250, 250));
                    p.setStrokeWidth(5);
                    for (int i = -1; i <= 1; i++) c.drawLine(256 + s * 45, 385 + i * 10, 256 + s * 190, 380 + i * 32, p);
                }
                p.setColor(Color.rgb(240, 120, 150));
                tri(c, p, 230, 348, 282, 348, 256, 376);
                break;
            case 3:
                p.setColor(Color.rgb(250, 196, 50));
                q.moveTo(60, 400); q.lineTo(40, 170); q.lineTo(150, 280); q.lineTo(256, 110); q.lineTo(362, 280);
                q.lineTo(472, 170); q.lineTo(452, 400); q.close();
                c.drawPath(q, p);
                p.setColor(Color.rgb(214, 150, 20));
                c.drawRect(58, 360, 454, 405, p);
                p.setColor(Color.rgb(214, 40, 70));
                c.drawCircle(256, 320, 26, p);
                p.setColor(Color.rgb(40, 110, 220));
                c.drawCircle(140, 335, 18, p);
                c.drawCircle(372, 335, 18, p);
                break;
            case 4:
                p.setColor(Color.rgb(120, 70, 220));
                tri(c, p, 256, 40, 120, 440, 392, 440);
                c.save();
                q.moveTo(256, 40); q.lineTo(120, 440); q.lineTo(392, 440); q.close();
                c.clipPath(q);
                p.setColor(Color.rgb(255, 210, 60));
                p.setStrokeWidth(34);
                for (int i = 0; i < 6; i++) c.drawLine(60, 170 + i * 85, 460, 60 + i * 85, p);
                c.restore();
                p.setColor(Color.rgb(255, 90, 130));
                c.drawCircle(256, 45, 38, p);
                break;
            case 5:
                p.setColor(Color.rgb(50, 32, 22));
                q.moveTo(256, 215);
                q.cubicTo(190, 160, 90, 190, 70, 270); q.cubicTo(50, 320, 10, 300, 12, 260);
                q.cubicTo(0, 370, 170, 370, 256, 285);
                q.cubicTo(342, 370, 512, 370, 500, 260); q.cubicTo(502, 300, 462, 320, 442, 270);
                q.cubicTo(422, 190, 322, 160, 256, 215);
                c.drawPath(q, p);
                break;
            case 6:
                p.setColor(Color.rgb(222, 34, 40));
                c.drawCircle(256, 256, 220, p);
                p.setColor(Color.argb(150, 255, 255, 255));
                c.drawOval(new RectF(150, 105, 245, 175), p);
                break;
            case 7:
                p.setColor(Color.rgb(235, 40, 95));
                heart(c, p, 140, 255, 112);
                heart(c, p, 372, 255, 112);
                c.drawRect(225, 225, 287, 243, p);
                p.setColor(Color.argb(110, 255, 255, 255));
                c.drawCircle(98, 215, 16, p);
                c.drawCircle(330, 215, 16, p);
                break;
            case 8:
                for (int s = -1; s <= 1; s += 2) {
                    p.setColor(Color.rgb(170, 24, 30));
                    q.reset();
                    q.moveTo(256 + s * 80, 400);
                    q.cubicTo(256 + s * 120, 300, 256 + s * 240, 280, 256 + s * 215, 110);
                    q.cubicTo(256 + s * 300, 270, 256 + s * 240, 380, 256 + s * 180, 430);
                    q.close();
                    c.drawPath(q, p);
                }
                break;
            case 9:
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(60);
                p.setColor(Color.argb(70, 255, 230, 120));
                c.drawOval(new RectF(70, 200, 442, 320), p);
                p.setStrokeWidth(24);
                p.setColor(Color.rgb(255, 224, 110));
                c.drawOval(new RectF(70, 200, 442, 320), p);
                break;
            case 10:
                p.setColor(Color.rgb(200, 28, 38));
                q.moveTo(90, 390); q.cubicTo(110, 170, 250, 70, 440, 150); q.cubicTo(480, 200, 470, 260, 455, 280);
                q.cubicTo(430, 220, 400, 220, 385, 240); q.lineTo(410, 390); q.close();
                c.drawPath(q, p);
                p.setColor(Color.rgb(248, 248, 250));
                c.drawRoundRect(new RectF(65, 355, 435, 430), 38, 38, p);
                c.drawCircle(455, 290, 38, p);
                break;
            default:
                break;
        }
        return b;
    }

    private static void tri(Canvas c, Paint p, float x1, float y1, float x2, float y2, float x3, float y3) {
        Path t = new Path();
        t.moveTo(x1, y1);
        t.lineTo(x2, y2);
        t.lineTo(x3, y3);
        t.close();
        c.drawPath(t, p);
    }

    private static void heart(Canvas c, Paint p, float x, float y, float r) {
        Path t = new Path();
        t.moveTo(x, y + r);
        t.cubicTo(x - r * 1.6f, y - r * 0.1f, x - r * 0.7f, y - r * 1.2f, x, y - r * 0.4f);
        t.cubicTo(x + r * 0.7f, y - r * 1.2f, x + r * 1.6f, y - r * 0.1f, x, y + r);
        c.drawPath(t, p);
    }
}
