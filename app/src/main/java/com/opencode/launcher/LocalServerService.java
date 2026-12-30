package com.opencode.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

public class LocalServerService extends Service {
    public static final String ACTION_START = "com.opencode.launcher.LOCAL_START";
    public static final String ACTION_STOP = "com.opencode.launcher.LOCAL_STOP";
    private static final String CHANNEL = "local_runtime";
    private static final int NID = 2201;

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, LocalServerService.class).setAction(ACTION_START);
        ContextCompat.startForegroundService(ctx, i);
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, LocalServerService.class).setAction(ACTION_STOP);
        try {
            ctx.startService(i);
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopPrefixFixup();
            AgentEventWatcher.stop();
            LocalRuntime.stop();
            ToolboxServer.stop();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        // La caja de herramientas viaja dentro del APK: se instala sola la
        // primera vez, sin que el usuario tenga que hacer nada.
        if (!LocalToolbox.complete(this)) {
            ToolboxService.installBundled(this);
        } else {
            // Autodiagnostico una vez, para dejar constancia en el registro
            // de que las herramientas responden dentro del sandbox.
            SharedPreferences sp = getSharedPreferences("app", MODE_PRIVATE);
            if (!sp.getBoolean("toolbox_selftest", false)) {
                sp.edit().putBoolean("toolbox_selftest", true).apply();
                new Thread(() -> ToolboxService.selfTest(this), "toolbox-selftest").start();
            }
        }
        ToolboxServer.start(this);
        startForeground(NID, notification());
        // El arranque nativo hace health checks HTTP: nunca en el hilo
        // principal (NetworkOnMainThreadException). El servicio ya es
        // foreground, asi que puede esperar en segundo plano.
        new Thread(() -> {
            try {
                // Los shims se reescriben en segundo plano (antes bloqueaban
                // el hilo principal del servicio en cada arranque).
                LocalToolbox.refreshShim(getApplicationContext());
                // La caja de herramientas se instala en segundo plano: no se
                // espera a que termine para arrancar el runtime. Cuando acabe,
                // ToolboxService reinicia el servidor con el PATH nuevo.
                LocalRuntime.ensureSdcardMount(getApplicationContext());
                boolean ok = LocalRuntime.start(getApplicationContext(), BuildConfig.SERVER_PORT);
                if (ok) {
                    // WARP va atado al servidor: si el usuario lo tiene
                    // activado, se levanta en cuanto el runtime responde.
                    WarpClient.init(getApplicationContext());
                    if (WarpClient.enabled(getApplicationContext())) {
                        WarpClient.startAsync(getApplicationContext(), null);
                    }
                    // La UI v2 corta su EventSource al ocultarse: el servicio
                    // mantiene uno propio para avisar en segundo plano.
                    if (BuildConfig.V2) {
                        AgentEventWatcher.start(getApplicationContext(), BuildConfig.SERVER_PORT);
                    }
                } else {
                    Log.w("OpenCodeLocal", "runtime nativo sin respuesta");
                }
            } catch (Exception e) {
                Log.w("OpenCodeLocal", "no se pudo arrancar el runtime: " + e, e);
                new Handler(Looper.getMainLooper()).post(() -> {
                    NotificationManager nm =
                            (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) {
                        nm.notify(NID, new NotificationCompat.Builder(this, CHANNEL)
                                .setSmallIcon(android.R.drawable.stat_notify_error)
                                .setContentTitle(ServerWatch.t(this, "OpenCode no arranc\u00f3", "OpenCode did not start"))
                                .setContentText(String.valueOf(e.getMessage()))
                                .setAutoCancel(true)
                                .build());
                    }
                    stopForeground(true);
                    stopSelf();
                });
            }
        }, "local-runtime-start").start();

        // Arreglo periodico del prefijo: tras instalar paquetes con pkg/apt, las
        // rutas y enlaces rotos se corrigen y el resolvedor se regenera sin
        // reiniciar el servidor. La firma cubre bin/, lib/, dpkg/status y
        // etc/apt: mirar solo la raiz del prefijo no detectaba instalaciones.
        // Se salta mientras el instalador trabaja para no competir por los
        // mismos ficheros; al terminar, LocalToolbox ya refresca una vez.
        startPrefixFixup(getApplicationContext());

        return START_STICKY;
    }

    private static Thread fixupThread;

    /** Un solo vigilante por proceso: onStartCommand se repite en cada
     *  arranque y antes dejaba un hilo mas por llamada. */
    private static synchronized void startPrefixFixup(Context app) {
        Thread prev = fixupThread;
        if (prev != null && prev.isAlive() && !prev.isInterrupted()) return;
        Thread t = new Thread(() -> {
            String lastSig = "";
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                try {
                    if (ToolboxService.isRunning()) continue;
                    java.io.File pref = LocalToolbox.prefix(app);
                    String sig = LocalToolbox.prefixSignature(pref);
                    if (!sig.equals(lastSig)) {
                        lastSig = sig;
                        LocalToolbox.fixupPrefix(pref);
                        CommandResolver.refresh(app);
                        // El refresco reescribe envoltorios en bin/: leer la
                        // firma despues evita regenerar en bucle.
                        lastSig = LocalToolbox.prefixSignature(pref);
                    }
                } catch (Exception ignored) {
                }
            }
        }, "prefix-fixup");
        t.setDaemon(true);
        fixupThread = t;
        t.start();
    }

    private static synchronized void stopPrefixFixup() {
        Thread t = fixupThread;
        fixupThread = null;
        if (t != null) t.interrupt();
    }

    @Override
    public void onDestroy() {
        stopPrefixFixup();
        AgentEventWatcher.stop();
        LocalRuntime.stop();
        ToolboxServer.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL,
                        ServerWatch.t(this, "Servidor local", "Local server"), NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int fl = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) fl |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, fl);

        Intent stop = new Intent(this, LocalServerService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, fl);

        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_opencode)
                .setContentTitle(ServerWatch.t(this, "OpenCode local", "OpenCode local"))
                .setContentText(ServerWatch.t(this, "Servidor en 127.0.0.1:", "Server on 127.0.0.1:") + BuildConfig.SERVER_PORT)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(0, ServerWatch.t(this, "Detener", "Stop"), stopPi)
                .build();
    }
}

