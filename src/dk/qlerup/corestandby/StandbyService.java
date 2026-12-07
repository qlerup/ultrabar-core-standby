package dk.qlerup.corestandby;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;
import android.view.Gravity;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class StandbyService extends Service {
    private static final String CHANNEL = "pc-standby";
    private static final int NOTIFICATION = 1;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Presence presence = new Presence();
    private final Runnable nextPoll = this::poll;
    private boolean polling;
    private SleepLog journal;
    private final Runnable sleepOffline = this::sleepIfOffline;
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            SharedPreferences prefs = SettingsState.preferences(StandbyService.this);
            String action = intent.getAction();
            if (android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                journal.record("Android Wi-Fi state " + wifiState(intent, "previous_wifi_state")
                        + " -> " + wifiState(intent, "wifi_state"));
                if (network != null && !destroyed && prefs.getBoolean("enabled", false)
                        && intent.getIntExtra(android.net.wifi.WifiManager.EXTRA_WIFI_STATE, -1)
                        == android.net.wifi.WifiManager.WIFI_STATE_DISABLED) {
                    worker.execute(network::restoreRadioIfOff);
                }
                return;
            }
            journal.record(Intent.ACTION_SCREEN_OFF.equals(action) ? "Screen off" : "Screen on");
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                waitingForLockScreenOff = false;
                dismissWakeStatus();
                return;
            }
            if (!Intent.ACTION_SCREEN_ON.equals(intent.getAction()) || destroyed
                    || !prefs.getBoolean("enabled", false)) return;
            // CB01 can report SCREEN_ON between lockNow() and its matching SCREEN_OFF.
            if (waitingForLockScreenOff) return;
            recoverOnWake = network != null;
            if (recoverOnWake) showWakeStatus("Checking Studio", "Tjekker Studio");
            clearManagedSleep(prefs);
            if (recoverOnWake && !polling) {
                handler.removeCallbacks(nextPoll);
                poll();
            }
            if (presence.offline()) {
                handler.removeCallbacks(sleepOffline);
                handler.postDelayed(sleepOffline, Presence.OFFLINE_VIEW_MS);
            }
        }
    };
    private static String wifiState(Intent intent, String extra) {
        switch (intent.getIntExtra(extra, -1)) {
            case android.net.wifi.WifiManager.WIFI_STATE_DISABLING: return "disabling";
            case android.net.wifi.WifiManager.WIFI_STATE_DISABLED: return "off";
            case android.net.wifi.WifiManager.WIFI_STATE_ENABLING: return "enabling";
            case android.net.wifi.WifiManager.WIFI_STATE_ENABLED: return "on";
            default: return "unknown";
        }
    }

    private PowerManager power;
    private PowerManager.WakeLock cpu;
    private Probe probe;
    private boolean slept;
    private boolean waitingForLockScreenOff;
    private boolean destroyed;
    private CoreNetwork network;
    private boolean recoverOnWake;

    private Toast wakeStatus;
    private int wakeGeneration;

    private void dismissWakeStatus() {
        wakeGeneration++;
        if (wakeStatus != null) wakeStatus.cancel();
        wakeStatus = null;
    }

    private void showWakeStatus(String english, String danish) {
        if (destroyed || !power.isInteractive()) return;
        String language = getResources().getConfiguration().getLocales().get(0).getLanguage();
        String message = "PC Standby \u00b7 " + ("da".equals(language) ? danish : english);
        if (wakeStatus == null) {
            wakeStatus = Toast.makeText(this, message, Toast.LENGTH_LONG);
            wakeStatus.setGravity(Gravity.CENTER, 0, 0);
        } else {
            wakeStatus.setText(message);
        }
        wakeStatus.show();
    }

    static boolean pause(Context context) {
        boolean saved = SettingsState.preferences(context).edit().putBoolean("enabled", false)
                .putBoolean("studioConnected", false).remove("studioConfirmed").remove("studioSlept").commit();
        context.stopService(new Intent(context, StandbyService.class));
        return SettingsState.restoreTimeout(context) && saved;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notifications().createNotificationChannel(new NotificationChannel(
                CHANNEL, "PC Standby", NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION, notification("Waiting for the paired PC"));
        power = getSystemService(PowerManager.class);
        journal = new SleepLog(this);
        journal.record("Service started, screen interactive=" + power.isInteractive());
        IntentFilter screens = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screens.addAction(Intent.ACTION_SCREEN_OFF);
        screens.addAction(android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION);
        registerReceiver(screenOn, screens);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = SettingsState.preferences(this);
        if (!prefs.getBoolean("enabled", false) || !SettingsState.ready(this)) {
            fail("Monitoring paused. Open PC Standby to check its permissions.");
            return START_NOT_STICKY;
        }
        if (probe == null) {
            try {
                if (!SettingsState.restoreTimeout(this)) {
                    fail("Monitoring paused. Core did not restore the screen timeout setting.");
                    return START_NOT_STICKY;
                }
                probe = StudioProbe.config(this).isFile()
                        ? new StudioProbe(this)
                        : new PcProbe(prefs.getString("ip", ""), prefs.getString("code", ""));
                if (probe instanceof StudioProbe) {
                    network = new CoreNetwork(getApplicationContext(), journal);
                    slept = prefs.getBoolean("studioSlept", false);
                    if (power.isInteractive()) clearManagedSleep(prefs);
                }
                cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PCStandby:Monitor");
                cpu.acquire();
                poll();
            } catch (GeneralSecurityException | IOException | IllegalArgumentException error) {
                fail("Monitoring paused. Open PC Standby to check pairing.");
                return START_NOT_STICKY;
            }
        }
        return START_STICKY;
    }

    private void poll() {
        if (destroyed) return;
        polling = true;
        long next = SystemClock.uptimeMillis() + Presence.INTERVAL_MS;
        final boolean wake = recoverOnWake;
        final int generation = wakeGeneration;
        recoverOnWake = false;
        worker.execute(() -> {
            boolean reply;
            try {
                reply = probe.ping();
            } catch (IOException unavailable) {
                reply = false;
            }
            if (network != null) {
                network.recover(!reply, wake && !reply, (english, danish) -> {
                    if (wake) handler.post(() -> {
                        if (generation == wakeGeneration) showWakeStatus(english, danish);
                    });
                });
            }
            final boolean authenticated = reply;
            handler.post(() -> {
                if (wake && generation == wakeGeneration && authenticated)
                    showWakeStatus("Studio connected", "Forbundet til Studio");
                update(authenticated, next);
            });
        });
    }

    private void update(boolean authenticated, long next) {
        SharedPreferences prefs = SettingsState.preferences(this);
        if (destroyed || !prefs.getBoolean("enabled", false)) return;
        if (!SettingsState.ready(this)) {
            fail("Monitoring paused. Restore the settings and device admin permissions.");
            return;
        }
        try {
            if (authenticated && !SettingsState.takeTimeout(this)) {
                fail("Monitoring paused. Core did not accept the screen timeout setting.");
                return;
            }
            Presence.Event event = presence.sample(authenticated);
            switch (event) {
                case CONNECTED:
                    journal.record("Authenticated PC reply");
                    handler.removeCallbacks(sleepOffline);
                    if (probe instanceof StudioProbe) {
                        prefs.edit().putBoolean("studioConnected", true).commit();
                    }
                    notifications().notify(NOTIFICATION, notification(
                            probe instanceof StudioProbe ? "Studio connected" : "Paired PC connected"));
                    break;
                case LOST:
                    journal.record("Three missed PC replies");
                    if (probe instanceof StudioProbe) {
                        prefs.edit().putBoolean("studioConnected", false).commit();
                    }
                    notifications().notify(NOTIFICATION, notification(
                            probe instanceof StudioProbe ? "Studio unreachable" : "Paired PC unreachable"));
                    sleepIfOffline();
                    break;
                default:
                    break;
            }
            if (presence.shouldRestoreScreen(authenticated, slept)) {
                if (!power.isInteractive()) wakeScreen();
                if (power.isInteractive()) clearManagedSleep(prefs);
            }
        } catch (SecurityException error) {
            fail("Monitoring paused. Core denied a display operation.");
            return;
        }
        polling = false;
        handler.postAtTime(nextPoll, recoverOnWake ? SystemClock.uptimeMillis() : next);
    }

    private void sleepIfOffline() {
        SharedPreferences prefs = SettingsState.preferences(this);
        if (destroyed || !prefs.getBoolean("enabled", false)
                || !presence.offline() || !power.isInteractive()) return;
        try {
            if (probe instanceof StudioProbe
                    && !prefs.edit().putBoolean("studioSlept", true).commit()) return;
            slept = true;
            waitingForLockScreenOff = true;
            journal.record("PC Standby requesting screen lock");
            getSystemService(DevicePolicyManager.class).lockNow();
        } catch (SecurityException error) {
            fail("Monitoring paused. Core denied a display operation.");
        }
    }

    private void clearManagedSleep(SharedPreferences prefs) {
        if (!slept) return;
        slept = false;
        if (probe instanceof StudioProbe) prefs.edit().remove("studioSlept").commit();
    }

    @SuppressWarnings("deprecation")
    private void wakeScreen() {
        PowerManager.WakeLock screen = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP
                        | PowerManager.ON_AFTER_RELEASE, "PCStandby:Reconnect");
        screen.acquire(2_000);
    }

    private NotificationManager notifications() {
        return getSystemService(NotificationManager.class);
    }

    private Notification notification(String message) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, SetupActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("PC Standby").setContentText(message)
                .setContentIntent(open).setOnlyAlertOnce(true).build();
    }

    private void fail(String message) {
        Log.w("PCStandby", message);
        stopForeground(true);
        pause(this);
        notifications().notify(NOTIFICATION, notification(message));
    }

    @Override
    public void onDestroy() {
        journal.record("Service stopping");
        destroyed = true;
        dismissWakeStatus();
        unregisterReceiver(screenOn);
        handler.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        if (network != null) network.close();
        if (cpu != null && cpu.isHeld()) cpu.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
