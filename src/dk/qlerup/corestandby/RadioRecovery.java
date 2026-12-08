package dk.qlerup.corestandby;

/** Allows one radio restart per sustained loss of Wi-Fi association. */
final class RadioRecovery {
    private long disconnectedSince = -1;
    private boolean attempted;

    void connected() {
        disconnectedSince = -1;
        attempted = false;
    }

    boolean shouldRestart(long now, boolean disconnected) {
        if (!disconnected) {
            disconnectedSince = -1;
            return false;
        }
        if (disconnectedSince < 0) disconnectedSince = now;
        if (attempted || now - disconnectedSince < 3L * Presence.INTERVAL_MS) return false;
        attempted = true;
        return true;
    }
}
