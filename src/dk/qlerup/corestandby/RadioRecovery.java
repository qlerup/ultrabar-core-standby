package dk.qlerup.corestandby;

/** Allows one accepted radio restart per sustained loss of Wi-Fi association. */
final class RadioRecovery {
    private long disconnectedSince = -1;
    private boolean accepted;
    private long retryAt;
    private long retryDelay = 60_000;

    void restartResult(long now, boolean success) {
        accepted = success;
        if (!success) {
            retryAt = now + retryDelay;
            retryDelay = Math.min(300_000, retryDelay * 2);
        }
    }

    void connected() {
        disconnectedSince = -1;
        accepted = false;
        retryAt = 0;
        retryDelay = 60_000;
    }

    boolean shouldRestart(long now, boolean disconnected) {
        if (!disconnected) {
            disconnectedSince = -1;
            return false;
        }
        if (disconnectedSince < 0) disconnectedSince = now;
        return !accepted && now >= retryAt && now - disconnectedSince >= 3L * Presence.INTERVAL_MS;
    }
}
