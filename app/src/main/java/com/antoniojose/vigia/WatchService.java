package com.antoniojose.vigia;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * Escucha las órdenes que llegan por Telegram (/camara, /estado, /foto, /video, /parar, /ayuda)
 * aunque Vigía esté cerrada. Solo obedece al chat configurado.
 */
public class WatchService extends Service {

    public static volatile long pauseUntil = 0;
    /** Última señal de vida de la cámara (la manda la web con beat()). */
    public static volatile long beat = 0;
    private long startedAt = 0;
    private long lastRelaunch = 0;
    private long relaunchedAt = 0;
    private static volatile HttpURLConnection current;
    private volatile boolean running = false;
    private Thread worker;

    static final String HELP = "📋 Órdenes de Vigía:\n"
            + "/camara – abre Vigía y arranca la cámara\n"
            + "/estado – cómo está la cámara\n"
            + "/foto – envía una foto ahora\n"
            + "/video – graba 15 s y envía el vídeo\n"
            + "/parar – detiene la cámara\n"
            + "/ayuda – esta lista";

    /** Interrumpe la escucha actual (para que la web pueda usar getUpdates sin choque). */
    public static void pause(int seconds) {
        pauseUntil = System.currentTimeMillis() + seconds * 1000L;
        HttpURLConnection c = current;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("watch", "Órdenes de Telegram", NotificationManager.IMPORTANCE_MIN));
        PendingIntent pi = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, "watch")
                .setContentTitle("Vigía escucha órdenes de Telegram")
                .setContentText("Envía /ayuda a tu bot para ver las órdenes")
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(3, n);
        if (!running) {
            running = true;
            startedAt = System.currentTimeMillis();
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "vigia-watch");
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        pause(0);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("vigia", MODE_PRIVATE);
    }

    private void loop() {
        boolean primed = false;
        String primedFor = "";
        while (running) {
            try {
                SharedPreferences sp = prefs();
                String token = sp.getString("tgToken", "");
                String chat = sp.getString("tgChat", "");
                guardCamera(sp, token, chat);
                if (token.isEmpty() || chat.isEmpty() || System.currentTimeMillis() < pauseUntil) {
                    Thread.sleep(3000);
                    continue;
                }
                long offset = sp.getLong("tgOffset", -1);
                if (!primed || !primedFor.equals(token) || offset < 0) {
                    // Primera vez: se ignoran las órdenes antiguas y se empieza desde la última.
                    JSONArray old = getUpdates(token, -1, 0);
                    long last = 0;
                    if (old != null && old.length() > 0) {
                        last = old.getJSONObject(old.length() - 1).getLong("update_id") + 1;
                    }
                    sp.edit().putLong("tgOffset", last).apply();
                    offset = last;
                    primed = true;
                    primedFor = token;
                }
                JSONArray ups = getUpdates(token, offset, 25);
                if (ups == null) {
                    continue;
                }
                for (int i = 0; i < ups.length(); i++) {
                    JSONObject u = ups.getJSONObject(i);
                    offset = u.getLong("update_id") + 1;
                    sp.edit().putLong("tgOffset", offset).apply();
                    JSONObject m = u.optJSONObject("message");
                    if (m == null) {
                        continue;
                    }
                    if (!String.valueOf(m.getJSONObject("chat").getLong("id")).equals(chat)) {
                        continue; // otra persona: se ignora
                    }
                    if (System.currentTimeMillis() / 1000 - m.optLong("date", 0) > 180) {
                        continue; // orden demasiado antigua
                    }
                    String text = m.optString("text", "").trim();
                    if (text.startsWith("/")) {
                        handle(token, chat, text);
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    /** Si la cámara debería estar encendida y lleva más de 90 s sin dar señales, avisa y la reinicia. */
    private void guardCamera(SharedPreferences sp, String token, String chat) {
        long now = System.currentTimeMillis();
        boolean tg = !token.isEmpty() && !chat.isEmpty();
        if (relaunchedAt > 0 && beat > relaunchedAt) {
            relaunchedAt = 0;
            if (tg) {
                reply(token, chat, "✅ La cámara vuelve a estar en marcha.");
            }
        }
        if (!sp.getBoolean("camWanted", false)) {
            return;
        }
        if (now - Math.max(beat, startedAt) < 90000 || now - lastRelaunch < 240000) {
            return;
        }
        lastRelaunch = now;
        relaunchedAt = now;
        if (tg) {
            reply(token, chat, "⚠️ La cámara dejó de responder (puede que el móvil la cerrara). La reinicio…");
        }
        MainActivity inst = MainActivity.instance;
        if (inst != null) {
            inst.restartCamera();
        } else {
            try {
                startActivity(new Intent(this, MainActivity.class).putExtra("quiet", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                if (tg) {
                    reply(token, chat, "⚠️ No he podido abrir la app. Revisa el permiso «Mostrar sobre otras apps» de Vigía.");
                }
            }
        }
    }

    private JSONArray getUpdates(String token, long offset, int timeout) {
        HttpURLConnection c = null;
        try {
            URL url = new URL("https://api.telegram.org/bot" + token + "/getUpdates?offset=" + offset
                    + "&timeout=" + timeout + "&allowed_updates=%5B%22message%22%5D");
            c = (HttpURLConnection) url.openConnection();
            current = c;
            c.setConnectTimeout(15000);
            c.setReadTimeout((timeout + 15) * 1000);
            if (c.getResponseCode() != 200) {
                Thread.sleep(5000);
                return null;
            }
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
            JSONObject j = new JSONObject(sb.toString());
            return j.optBoolean("ok") ? j.getJSONArray("result") : null;
        } catch (Exception e) {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
            }
            return null;
        } finally {
            current = null;
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private void reply(String token, String chat, String text) {
        try {
            URL url = new URL("https://api.telegram.org/bot" + token + "/sendMessage");
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            String body = "chat_id=" + URLEncoder.encode(chat, "UTF-8") + "&text=" + URLEncoder.encode(text, "UTF-8");
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) {
        }
    }

    private void handle(String token, String chat, String text) {
        String cmd = text.split("\\s+")[0].toLowerCase();
        int at = cmd.indexOf('@');
        if (at > 0) {
            cmd = cmd.substring(0, at);
        }
        if (cmd.equals("/ayuda") || cmd.equals("/help") || cmd.equals("/start")) {
            reply(token, chat, HELP);
            return;
        }
        if (cmd.equals("/camara")) {
            MainActivity inst = MainActivity.instance;
            if (inst != null) {
                inst.runCmd("camara");
            } else {
                Intent open = new Intent(this, MainActivity.class).putExtra("quiet", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    startActivity(open);
                    reply(token, chat, "📷 Abriendo Vigía… la cámara arrancará en unos segundos.");
                } catch (Exception e) {
                    reply(token, chat, "⚠️ No he podido abrir la app.");
                }
                if (!Settings.canDrawOverlays(this)) {
                    reply(token, chat, "⚠️ Si no se abre, falta el permiso «Mostrar sobre otras apps» para Vigía en los ajustes del móvil.");
                }
            }
            return;
        }
        if (cmd.equals("/estado") || cmd.equals("/foto") || cmd.equals("/video") || cmd.equals("/vídeo") || cmd.equals("/parar")) {
            MainActivity inst = MainActivity.instance;
            if (inst == null) {
                reply(token, chat, "📴 La app está cerrada. Envía /camara para abrirla y arrancar la cámara.");
            } else {
                inst.runCmd(cmd.substring(1).replace("í", "i"));
            }
            return;
        }
        reply(token, chat, "No conozco esa orden. Envía /ayuda para ver la lista.");
    }
}
