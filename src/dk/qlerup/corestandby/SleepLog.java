package dk.qlerup.corestandby;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;

final class SleepLog {
    private final File current;
    private final File previous;

    SleepLog(Context context) {
        current = new File(context.getFilesDir(), "standby-events.log");
        previous = new File(context.getFilesDir(), "standby-events.previous.log");
    }

    void record(String event) {
        synchronized (SleepLog.class) {
            try {
                if (current.length() >= 65536) {
                    Files.move(current.toPath(), previous.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                String line = Instant.now() + " up=" + SystemClock.elapsedRealtime() / 1000
                        + "s " + event + "\n";
                try (FileOutputStream stream = new FileOutputStream(current, true)) {
                    stream.write(line.getBytes(StandardCharsets.UTF_8));
                    stream.getFD().sync();
                }
            } catch (IOException error) {
                Log.w("PCStandby", "Could not persist sleep diagnostics", error);
            }
        }
    }

    String recent() {
        synchronized (SleepLog.class) {
            try {
                StringBuilder entries = new StringBuilder();
                for (File file : new File[]{previous, current}) {
                    if (file.isFile()) entries.append(new String(Files.readAllBytes(file.toPath()),
                            StandardCharsets.UTF_8));
                }
                if (entries.length() == 0) return "No events recorded yet.";
                String[] lines = entries.toString().split("\n");
                StringBuilder newestFirst = new StringBuilder();
                for (int i = lines.length - 1; i >= Math.max(0, lines.length - 80); i--)
                    newestFirst.append(lines[i]).append('\n');
                return newestFirst.toString();
            } catch (IOException error) {
                return "Could not read diagnostics: " + error.getMessage();
            }
        }
    }
}
