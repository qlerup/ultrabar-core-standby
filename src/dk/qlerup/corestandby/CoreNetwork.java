package dk.qlerup.corestandby;

import android.content.Context;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.TimeUnit;

/** Network recovery for a Studio-managed CB01 on LineOS. */
@SuppressWarnings("deprecation")
final class CoreNetwork {
    private final WifiManager wifi;
    private final WifiManager.WifiLock lock;
    private long nextRestart;
    private boolean restartAfterJoin;
    private boolean closed;

    CoreNetwork(Context context) {
        wifi = context.getSystemService(WifiManager.class);
        lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PCStandby:WiFi");
        lock.acquire();
    }

    interface Status {
        void show(String english, String danish);
    }

    synchronized void recover(boolean unavailable, boolean manualWake, Status status) {
        if (closed || (!unavailable && !restartAfterJoin)) return;
        try {
            restartAfterJoin |= manualWake;
            if (!wifi.isWifiEnabled()) {
                restartAfterJoin = true;
                status.show("Turning on Wi-Fi", "T\u00e6nder Wi-Fi");
                if (!wifi.setWifiEnabled(true)) Log.w("PCStandby", "Wi-Fi enable request declined");
                return;
            }
            WifiInfo connection = wifi.getConnectionInfo();
            if (connection.getSupplicantState() != SupplicantState.COMPLETED || connection.getIpAddress() == 0) {
                restartAfterJoin = true;
                status.show("Connecting to Wi-Fi", "Forbinder til Wi-Fi");
                if (!wifi.reconnect()) Log.w("PCStandby", "Wi-Fi reconnect request declined");
                return;
            }
            if (manualWake) status.show("Waiting for Studio", "Venter p\u00e5 Studio");
            if (!"CB01".equals(Build.MODEL) || SystemClock.elapsedRealtime() < nextRestart) return;
            if (!restartAfterJoin && listening()) return;
            restartAfterJoin = false;
            nextRestart = SystemClock.elapsedRealtime() + 120_000;
            // The CB01 init rules stop adbd on 0 and restore TCP port 5555 on 1.
            if (!"1".equals(property("persist.sys.wifi_adb.enabled"))) return;
            try {
                status.show("Wi-Fi connected \u00b7 Restarting ADB", "Wi-Fi forbundet \u00b7 Genstarter ADB");
                setAdb("0");
                long deadline = SystemClock.elapsedRealtime() + 2000;
                while (!"-1".equals(property("service.adb.tcp.port"))
                        && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
            } finally {
                setAdb("1");
            }
            Log.i("PCStandby", "Cycled Wi-Fi ADB after WLAN acquired an address");
        } catch (IOException | SecurityException error) {
            Log.w("PCStandby", "Core network recovery failed", error);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private String property(String name) throws IOException {
        Process read = new ProcessBuilder("/system/bin/getprop", name).start();
        try (BufferedReader input = new BufferedReader(new InputStreamReader(read.getInputStream()))) {
            return input.readLine();
        } finally {
            read.destroy();
        }
    }

    private void setAdb(String value) throws IOException, InterruptedException {
        Process change = new ProcessBuilder("/system/bin/setprop", "persist.sys.wifi_adb.enabled", value).start();
        try {
            if (!change.waitFor(2, TimeUnit.SECONDS) || change.exitValue() != 0)
                throw new IOException("LineOS declined Wi-Fi ADB setting " + value);
        } finally {
            change.destroy();
        }
    }

    private boolean listening() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 5555), 500);
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    synchronized void close() {
        closed = true;
        if (lock.isHeld()) lock.release();
    }
}
