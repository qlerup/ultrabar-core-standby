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
import java.net.InetAddress;
import java.net.NetworkInterface;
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
    private long disconnectedSince = -1;
    private boolean cycledWifi;
    private boolean enableAfterCycle;
    private boolean closed;
    private int knownGateway;
    private int gatewayNetwork = -1;
    private int missed;
    private boolean refreshed;
    private long nextGatewayBaseline;
    private String lastGatewayState;

    private final SleepLog journal;
    private String lastSnapshot;

    CoreNetwork(Context context, SleepLog journal) {
        this.journal = journal;
        wifi = context.getSystemService(WifiManager.class);
        lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PCStandby:WiFi");
        lock.acquire();
    }

    interface Status {
        void show(String english, String danish);
    }

    synchronized void recover(boolean unavailable, boolean manualWake, Status status) {
        if (closed) return;
        try {
            WifiInfo connection = wifi.getConnectionInfo();
            String snapshot = "Poll: Studio reply=" + !unavailable + ", radio=" + wifi.getWifiState()
                    + ", association=" + (connection == null ? "unknown" : connection.getSupplicantState())
                    + ", IPv4 assigned=" + (connection != null && connection.getIpAddress() != 0);
            if (!snapshot.equals(lastSnapshot)) {
                journal.record(snapshot);
                lastSnapshot = snapshot;
            }
        } catch (SecurityException error) {
            Log.w("PCStandby", "Wi-Fi snapshot unavailable", error);
        }
        if (!unavailable) {
            missed = 0;
            refreshed = false;
            if ("CB01".equals(Build.MODEL) && SystemClock.elapsedRealtime() >= nextGatewayBaseline) {
                checkGateway();
                nextGatewayBaseline = SystemClock.elapsedRealtime() + 300_000;
            }
            disconnectedSince = -1;
            cycledWifi = false;
            restartAfterJoin = false;
            if (!enableAfterCycle) return;
        }
        try {
            if (missed < 3) missed++;
            restartAfterJoin |= manualWake;
            int state = wifi.getWifiState();
            if (state == WifiManager.WIFI_STATE_ENABLING || state == WifiManager.WIFI_STATE_DISABLING) return;
            if (enableAfterCycle || state == WifiManager.WIFI_STATE_DISABLED) {
                restartAfterJoin = true;
                status.show("Turning on Wi-Fi", "T\u00e6nder Wi-Fi");
                if (requestWifi(true)) enableAfterCycle = false;
                else Log.w("PCStandby", "Wi-Fi enable request declined");
                return;
            }
            if (state != WifiManager.WIFI_STATE_ENABLED) return;
            WifiInfo connection = wifi.getConnectionInfo();
            boolean associated = connection != null && connection.getSupplicantState() == SupplicantState.COMPLETED
                    && connection.getIpAddress() != 0;
            boolean gatewayLost = associated && "CB01".equals(Build.MODEL) && !checkGateway();
            if (!associated || gatewayLost) {
                restartAfterJoin = true;
                long now = SystemClock.elapsedRealtime();
                if (disconnectedSince < 0) disconnectedSince = now;
                // Give association and DHCP three normal poll intervals before cycling the radio.
                if (!cycledWifi && "CB01".equals(Build.MODEL)
                        && now - disconnectedSince >= 3L * Presence.INTERVAL_MS) {
                    status.show("Restarting Wi-Fi", "Genstarter Wi-Fi");
                    if (requestWifi(false)) {
                        enableAfterCycle = true;
                        cycledWifi = true;
                        Log.i("PCStandby", "Cycling Wi-Fi after prolonged association or DHCP failure");
                        return;
                    }
                    Log.w("PCStandby", "Wi-Fi restart request declined");
                }
                // A completed association with no IPv4 address is still waiting for DHCP.
                if (connection != null && connection.getSupplicantState() == SupplicantState.COMPLETED) return;
                status.show("Connecting to Wi-Fi", "Forbinder til Wi-Fi");
                if (!wifi.reconnect()) Log.w("PCStandby", "Wi-Fi reconnect request declined");
                return;
            }
            disconnectedSince = -1;
            cycledWifi = false;
            if (manualWake) status.show("Waiting for Studio", "Venter p\u00e5 Studio");
            if (!"CB01".equals(Build.MODEL) || SystemClock.elapsedRealtime() < nextRestart) return;
            // A loopback listener alone cannot prove that the PC can reach adbd over WLAN.
            if (!restartAfterJoin && (missed < 3 || refreshed) && listening()) return;
            restartAfterJoin = false;
            nextRestart = SystemClock.elapsedRealtime() + 120_000;
            // The CB01 init rules stop adbd on 0 and restore TCP port 5555 on 1.
            if (!"1".equals(property("persist.sys.wifi_adb.enabled"))) return;
            try {
                status.show("Wi-Fi connected \u00b7 Restarting ADB", "Wi-Fi forbundet \u00b7 Genstarter ADB");
                setAdb("0");
                long deadline = SystemClock.elapsedRealtime() + 2000;
                while (!"stopped".equals(property("init.svc.adbd"))
                        && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
                journal.record("ADB stop observed=" + "stopped".equals(property("init.svc.adbd")));
            } finally {
                setAdb("1");
            }
            long readyDeadline = SystemClock.elapsedRealtime() + 3000;
            while (!(refreshed = "running".equals(property("init.svc.adbd")) && listening())
                    && SystemClock.elapsedRealtime() < readyDeadline) SystemClock.sleep(100);
            restartAfterJoin = !refreshed;
            journal.record("ADB running and TCP 5555 listening=" + refreshed);
        } catch (IOException | SecurityException error) {
            journal.record("Recovery failed: " + error.getMessage());
            Log.w("PCStandby", "Core network recovery failed", error);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // A router that has never answered on this network may simply block echo requests.
    private boolean checkGateway() {
        try {
            android.net.DhcpInfo lease = wifi.getDhcpInfo();
            if (lease == null || lease.gateway == 0 || lease.ipAddress == 0) return true;
            WifiInfo info = wifi.getConnectionInfo();
            if (info == null) return true;
            int networkId = info.getNetworkId();
            if (networkId != gatewayNetwork) {
                gatewayNetwork = networkId;
                knownGateway = 0;
            }
            NetworkInterface wlan = NetworkInterface.getByInetAddress(ipv4(lease.ipAddress));
            if (wlan == null) return true;
            boolean reachable = ipv4(lease.gateway).isReachable(wlan, 1, 1500);
            String state = reachable ? "reachable" : knownGateway == lease.gateway ? "unreachable" : "unconfirmed";
            if (!state.equals(lastGatewayState)) {
                journal.record("Wi-Fi gateway " + state);
                lastGatewayState = state;
            }
            if (reachable) knownGateway = lease.gateway;
            return reachable || knownGateway != lease.gateway;
        } catch (IOException | SecurityException error) {
            Log.w("PCStandby", "Could not check Wi-Fi gateway", error);
            return true;
        }
    }

    private static InetAddress ipv4(int value) throws IOException {
        return InetAddress.getByAddress(new byte[] {
                (byte) value, (byte) (value >>> 8), (byte) (value >>> 16), (byte) (value >>> 24)});
    }

    private boolean requestWifi(boolean enable) {
        journal.record("PC Standby requesting Wi-Fi " + (enable ? "on" : "off"));
        boolean accepted = wifi.setWifiEnabled(enable);
        if (!accepted) journal.record("Android declined Wi-Fi request");
        return accepted;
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
        journal.record("PC Standby requesting Wi-Fi ADB=" + value);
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
        try {
            if (enableAfterCycle && !requestWifi(true))
                Log.w("PCStandby", "Wi-Fi enable request declined during shutdown");
        } finally {
            if (lock.isHeld()) lock.release();
        }
    }
}
