package com.antoniojose.vigia;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;

/** Al encender (y desbloquear) el móvil, abre Vigía para que la cámara arranque sola. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        try {
            android.content.SharedPreferences sp = ctx.getSharedPreferences("vigia", Context.MODE_PRIVATE);
            if (!sp.getString("tgToken", "").isEmpty()) {
                ctx.startForegroundService(new Intent(ctx, WatchService.class));
            }
        } catch (Exception ignored) {
        }
        Intent open = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            if (Settings.canDrawOverlays(ctx)) {
                ctx.startActivity(open);
                return;
            }
        } catch (Exception ignored) {
        }
        // Sin permiso para abrirse sola: aviso para tocar y arrancar.
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("boot", "Arranque", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent pi = PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(2, new Notification.Builder(ctx, "boot")
                .setContentTitle("Vigía")
                .setContentText("Toca para poner en marcha la cámara")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build());
    }
}
