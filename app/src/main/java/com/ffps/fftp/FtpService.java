package com.ffps.fftp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/** Foreground service that owns the FTP server and shows the status-bar notification. */
public class FtpService extends Service {
    private static final String CHANNEL = "fftp";
    private static final int NOTIFICATION_ID = 1;
    private static final int BIND_ATTEMPTS = 10;
    private static final long BIND_RETRY_MS = 1000;
    private static final long ADDRESS_POLL_MS = 10000;

    /** True while the server socket is listening. */
    static volatile boolean running;
    /** Last start error (null if none). */
    static volatile String error;
    /** True from the moment a start was requested until the service is destroyed. */
    static volatile boolean active;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile FtpServer server;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private BroadcastReceiver netReceiver;
    private String lastText;

    private final Runnable addressPoll = new Runnable() {
        public void run() {
            refreshNotification();
            main.postDelayed(this, ADDRESS_POLL_MS);
        }
    };

    static void start(Context c) {
        active = true;
        try {
            Intent i = new Intent(c, FtpService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (RuntimeException e) {
            active = false;
        }
    }

    /** IPv4 addresses of this device (without loopback), private-network ones first. */
    static List<String> addresses() {
        List<String> local = new ArrayList<String>();
        List<String> other = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        (a.isSiteLocalAddress() ? local : other).add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        local.addAll(other);
        return local;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        int port = Prefs.port(this);
        String text = notificationText(port);
        lastText = text;
        // Must be called promptly after startForegroundService() on Android 8+.
        startForeground(NOTIFICATION_ID, buildNotification(text));

        if (!Prefs.enabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        active = true;

        // Repeated start requests (two boot broadcasts, a launcher/kiosk opening the app, ...)
        // are harmless: the server is already started or is being started.
        if (server != null) return START_STICKY;

        error = null;
        final FtpServer s = new FtpServer(port, Prefs.user(this), Prefs.pass(this),
                Environment.getExternalStorageDirectory());
        s.setListener(new FtpServer.Listener() {
            public void onFileChanged(java.io.File file) {
                MediaSync.sync(getApplicationContext(), file);
            }
        });
        server = s;
        // Bind off the main thread (StrictMode forbids network calls there).
        new Thread(new Runnable() {
            public void run() {
                bind(s);
            }
        }, "fftp-start").start();

        acquireLocks();
        watchNetwork();
        return START_STICKY;
    }

    /** Binds the port, retrying for a few seconds (the old socket may still be closing). */
    private void bind(FtpServer s) {
        IOException last = null;
        for (int i = 0; i < BIND_ATTEMPTS; i++) {
            if (server != s) return; // stopped or replaced meanwhile
            try {
                s.start();
                if (server == s) running = true;
                return;
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(BIND_RETRY_MS);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
        if (server != s) return;
        error = String.valueOf(last == null ? "?" : last.getMessage());
        running = false;
        main.post(new Runnable() {
            public void run() {
                Toast.makeText(FtpService.this, getString(R.string.start_failed, error),
                        Toast.LENGTH_LONG).show();
            }
        });
        stopSelf();
    }

    @Override
    public void onDestroy() {
        unwatchNetwork();
        stopServer();
        running = false;
        active = false;
        releaseLocks();
        stopForeground(true);
        super.onDestroy();
    }

    private void stopServer() {
        FtpServer s = server;
        server = null;
        if (s != null) s.stop();
        running = false;
    }

    // ---- address shown in the notification ----

    private String notificationText(int port) {
        List<String> ips = addresses();
        if (ips.isEmpty()) return getString(R.string.notif_no_network, port);
        return "ftp://" + ips.get(0) + ":" + port;
    }

    private void refreshNotification() {
        if (server == null) return;
        String text = notificationText(Prefs.port(this));
        if (text.equals(lastText)) return;
        lastText = text;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    @SuppressWarnings("deprecation")
    private void watchNetwork() {
        if (netReceiver != null) return;
        netReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                refreshNotification();
            }
        };
        registerReceiver(netReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        // Fallback for cases without a broadcast (hotspot, Ethernet, slow DHCP).
        main.postDelayed(addressPoll, ADDRESS_POLL_MS);
    }

    private void unwatchNetwork() {
        main.removeCallbacks(addressPoll);
        if (netReceiver != null) {
            try {
                unregisterReceiver(netReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            netReceiver = null;
        }
    }

    // ---- locks and notification ----

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fftp:server");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "fftp");
                wifiLock.setReferenceCounted(false);
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) {
            // Locks are best-effort.
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
    }

    private int piFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private Notification buildNotification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).putExtra(MainActivity.EXTRA_SETTINGS, true), piFlags());
        // A broadcast, not a service start: stopping must work even when the app has no
        // visible UI and background service starts are restricted (Android 8+).
        PendingIntent stop = PendingIntent.getBroadcast(this, 1, new Intent(this, StopReceiver.class), piFlags());

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(
                    new NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
        }
        return b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(0, getString(R.string.stop), stop)
                .build();
    }
}
