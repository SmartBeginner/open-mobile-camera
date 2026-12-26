package com.blue3dge.omc;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/** Mantém a câmera e o servidor ativos com a tela apagada ou o app em segundo plano. */
public final class StreamService extends Service {
    static final String STOP = "stop";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("stream", "Transmissão", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, StreamService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "stream")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("OMC ativo")
                .setContentText("Pronto para enviar a câmera ao PC")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Parar", stop).build())
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                startForeground(1, n, type);
            } else {
                startForeground(1, n);
            }
        } catch (RuntimeException e) {
            Log.e("OMC", "serviço", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        Engine.get(this).start();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (Engine.get(this).server.streaming() == 0) stopSelf();
    }

    @Override
    public void onDestroy() {
        Engine.get(this).stop();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
