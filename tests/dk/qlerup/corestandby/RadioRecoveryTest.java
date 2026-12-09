package dk.qlerup.corestandby;

public final class RadioRecoveryTest {
    private static void poll(RadioRecovery recovery, long ms, boolean disconnected, boolean restart) {
        if (recovery.shouldRestart(ms, disconnected) != restart)
            throw new AssertionError("Unexpected radio restart decision at " + ms);
    }

    public static void main(String[] args) {
        RadioRecovery recovery = new RadioRecovery();
        poll(recovery, 0, false, false);
        poll(recovery, 300_000, false, false);
        poll(recovery, 330_000, true, false);
        poll(recovery, 390_000, false, false); // Association or DHCP in progress.
        poll(recovery, 420_000, true, false);
        poll(recovery, 509_999, true, false);
        poll(recovery, 510_000, true, true);
        recovery.restartResult(510_000, false);
        poll(recovery, 569_999, true, false);
        poll(recovery, 570_000, true, true);
        recovery.restartResult(570_000, false);
        poll(recovery, 689_999, true, false);
        poll(recovery, 690_000, true, true);
        recovery.restartResult(690_000, true);
        poll(recovery, 700_000, false, false); // Radio cycling.
        poll(recovery, 730_000, true, false);
        poll(recovery, 900_000, true, false);
        recovery.connected();
        poll(recovery, 930_000, true, false);
        poll(recovery, 1_020_000, true, true);
        System.out.println("Radio recovery tests passed");
    }
}
