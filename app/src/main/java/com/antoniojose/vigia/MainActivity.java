package com.antoniojose.vigia;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * Vigía para Android: abre la web de Vigía en pantalla completa, con la pantalla
 * siempre encendida, los permisos de cámara y micrófono concedidos una sola vez
 * y control del brillo (para la "pantalla negra").
 */
public class MainActivity extends Activity {

    private static final String START_URL = "https://antoniojose31.github.io/vigia/";
    private static final String HOST = "antoniojose31.github.io";
    private static final int REQ_PERMS = 1;

    static volatile MainActivity instance;
    private View shade;
    private volatile long quietUntil = 0;
    private boolean dimOn = false;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private WebView web;
    private PermissionRequest pendingWebPermission;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;

        // La pantalla no se apaga nunca mientras la app está abierta.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Si se lanza con el móvil bloqueado (p. ej. tras reiniciar), se muestra y enciende la pantalla.
        setShowWhenLocked(true);

        web = new WebView(this) {
            // Truco: aunque la pantalla se apague, el WebView sigue "visible" y la cámara no se pausa.
            @Override
            protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(View.VISIBLE);
            }
        };
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        shade = new View(this);
        shade.setBackgroundColor(android.graphics.Color.BLACK);
        shade.setVisibility(View.GONE);
        root.addView(shade, new android.widget.FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        if (getIntent() != null && getIntent().getBooleanExtra("quiet", false)) {
            enterQuiet();
        }

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        // Solo la página de Vigía puede usar este puente (la navegación a otros sitios sale al navegador).
        web.addJavascriptInterface(new Bridge(), "VigiaNative");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                // Si el motor web se cae, se reinicia la pantalla y la cámara vuelve a arrancar sola.
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        recreate();
                    }
                });
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                // Cada carga de página (p. ej. al salir de la cámara) para el servicio.
                stopService(new Intent(MainActivity.this, CamService.class));
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!HOST.equals(request.getOrigin().getHost())) {
                            request.deny();
                            return;
                        }
                        if (hasMediaPerms()) {
                            request.grant(request.getResources());
                        } else {
                            pendingWebPermission = request;
                            askMediaPerms();
                        }
                    }
                });
            }
        });

        web.loadUrl(START_URL);
        startWatchIfConfigured();

        if (hasMediaPerms()) {
            askBatteryExemption();
        } else {
            askMediaPerms();
        }
    }

    /**
     * Arranque discreto (orden de Telegram): enciende la pantalla solo lo imprescindible para que
     * Android deje usar la cámara, con brillo mínimo y todo en negro desde el primer fotograma.
     */
    private void enterQuiet() {
        quietUntil = System.currentTimeMillis() + 90000;
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        applyBrightness(true);
        if (shade != null) {
            shade.setVisibility(View.VISIBLE);
        }
        // Seguridad: si la web no llega a poner su pantalla negra, se quita la cortina a los 25 s.
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (shade != null) {
                    shade.setVisibility(View.GONE);
                }
                if (!dimOn) {
                    applyBrightness(false);
                }
            }
        }, 25000);
    }

    private void applyBrightness(boolean low) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = low ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("quiet", false)) {
            enterQuiet();
        }
    }

    private void startWatchIfConfigured() {
        try {
            SharedPreferences sp = getSharedPreferences("vigia", MODE_PRIVATE);
            if (!sp.getString("tgToken", "").isEmpty() && !sp.getString("tgChat", "").isEmpty()) {
                startForegroundService(new Intent(this, WatchService.class));
            }
        } catch (Exception ignored) {
        }
    }

    /** Orden recibida por Telegram: se pasa a la web, que ya sabe hacerla. */
    /** Reinicia la pantalla de la cámara (la usa el vigilante cuando la web deja de dar señales). */
    void restartCamera() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    getIntent().putExtra("quiet", true);
                    recreate();
                } catch (Exception ignored) {
                }
            }
        });
    }

    void runCmd(final String name) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (name.equals("camara")) {
                    enterQuiet();
                    try {
                        startActivity(new Intent(MainActivity.this, MainActivity.class).putExtra("quiet", true)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                    } catch (Exception ignored) {
                    }
                }
                if (web != null) {
                    web.evaluateJavascript("window.vigiaCmd && window.vigiaCmd('" + name + "')", null);
                }
            }
        });
    }

    private void openSettingScreen(String name) {
        String pkg = getPackageName();
        try {
            if (name.equals("battery")) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (!pm.isIgnoringBatteryOptimizations(pkg)) {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + pkg)));
                } else {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
                return;
            }
            if (name.equals("overlay")) {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + pkg)));
                return;
            }
            if (name.equals("notif")) {
                startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg));
                return;
            }
            if (name.equals("media")) {
                askMediaPerms();
                return;
            }
            if (name.equals("autostart")) {
                String[][] known = {
                        {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                        {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
                        {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                        {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                        {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                        {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                        {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"}
                };
                for (String[] k : known) {
                    try {
                        startActivity(new Intent().setComponent(new ComponentName(k[0], k[1])));
                        return;
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
        } catch (Exception ignored) {
        }
    }

    private boolean hasMediaPerms() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void askMediaPerms() {
        requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMS) {
            return;
        }
        if (pendingWebPermission != null) {
            if (hasMediaPerms()) {
                pendingWebPermission.grant(pendingWebPermission.getResources());
            } else {
                pendingWebPermission.deny();
            }
            pendingWebPermission = null;
        }
        askBatteryExemption();
    }

    /** Pide una sola vez que Android no duerma la app para ahorrar batería. */
    private void askBatteryExemption() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            SharedPreferences sp = getSharedPreferences("vigia", MODE_PRIVATE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())
                    && !sp.getBoolean("askedBattery", false)) {
                sp.edit().putBoolean("askedBattery", true).apply();
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        askOverlay();
    }

    /** Pide una sola vez "Mostrar sobre otras apps": permite que la app se abra sola al encender el móvil. */
    private void askOverlay() {
        try {
            SharedPreferences sp = getSharedPreferences("vigia", MODE_PRIVATE);
            if (hasMediaPerms() && sp.getBoolean("askedBattery", false)
                    && !Settings.canDrawOverlays(this) && !sp.getBoolean("askedOverlay", false)) {
                sp.edit().putBoolean("askedOverlay", true).apply();
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    /** Se ignora el botón Atrás para no cerrar la cámara sin querer (se sale con Inicio). */
    @Override
    public void onBackPressed() {
    }

    @Override
    protected void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        stopService(new Intent(this, CamService.class));
        if (web != null) {
            web.destroy();
        }
        super.onDestroy();
    }

    /** Funciones nativas que la web puede usar. */
    private class Bridge {
        @JavascriptInterface
        public void setActive(final boolean on) {
            getSharedPreferences("vigia", MODE_PRIVATE).edit().putBoolean("camWanted", on).apply();
            WatchService.beat = System.currentTimeMillis();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(MainActivity.this, CamService.class);
                    if (on) {
                        startForegroundService(i);
                    } else {
                        stopService(i);
                    }
                }
            });
        }

        /** La web avisa cada pocos segundos de que la cámara sigue viva (lo vigila WatchService). */
        @JavascriptInterface
        public void beat() {
            WatchService.beat = System.currentTimeMillis();
        }

        /** La web entrega aquí el bot de Telegram para que el servicio escuche las órdenes. */
        @JavascriptInterface
        public void setTelegram(String token, String chat) {
            SharedPreferences sp = getSharedPreferences("vigia", MODE_PRIVATE);
            String oldToken = sp.getString("tgToken", "");
            sp.edit().putString("tgToken", token).putString("tgChat", chat)
                    .putLong("tgOffset", oldToken.equals(token) ? sp.getLong("tgOffset", -1) : -1).apply();
            if (token.isEmpty() || chat.isEmpty()) {
                stopService(new Intent(MainActivity.this, WatchService.class));
            } else {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        startWatchIfConfigured();
                    }
                });
            }
        }

        /** Pausa la escucha unos segundos (la web necesita leer los mensajes para detectar el chat). */
        @JavascriptInterface
        public void pauseTelegram(int seconds) {
            WatchService.pause(seconds);
        }

        /** Estado de las exenciones que necesita la app para no ser cerrada. */
        @JavascriptInterface
        public String status() {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                return "{\"battery\":" + pm.isIgnoringBatteryOptimizations(getPackageName())
                        + ",\"overlay\":" + Settings.canDrawOverlays(MainActivity.this)
                        + ",\"notif\":" + nm.areNotificationsEnabled()
                        + ",\"media\":" + hasMediaPerms() + "}";
            } catch (Exception e) {
                return "{}";
            }
        }

        /** Abre la pantalla de ajustes del sistema que corresponda. */
        @JavascriptInterface
        public void openSetting(final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openSettingScreen(name);
                }
            });
        }

        @JavascriptInterface
        public boolean isApp() {
            return true;
        }

        /** on = true: brillo al mínimo (pantalla negra). on = false: vuelve al brillo del sistema. */
        @JavascriptInterface
        public void setDim(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    dimOn = on;
                    applyBrightness(on);
                    if (shade != null) {
                        shade.setVisibility(View.GONE);   // la pantalla negra de la web ya tapa todo
                    }
                }
            });
        }

        /** true si la app se abrió "en silencio" por una orden de Telegram. */
        @JavascriptInterface
        public boolean isQuiet() {
            return System.currentTimeMillis() < quietUntil;
        }
    }
}
