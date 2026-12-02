package com.telecast.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

/**
 * Foreground service held while an external player streams from StreamServer.
 * With VLC on screen Telecast is a background process, and Android squeezes
 * background processes onto a small CPU budget, too little for gramjs to
 * download and decrypt a movie in JS. A foreground service keeps normal
 * priority. Started at hand-off (app still in front), stopped when Telecast
 * comes back to the front (MainActivity.onResume).
 */
public class StreamService extends Service {
    private static final String CHANNEL = "streaming";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = new NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Telecast")
            .setContentText("Streaming to your video player")
            .setOngoing(true)
            .build();
        ServiceCompat.startForeground(this, 1, n,
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK : 0);
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
