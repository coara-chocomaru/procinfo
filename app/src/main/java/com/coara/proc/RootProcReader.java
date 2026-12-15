package com.coara.proc;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class RootProcReader {
    private static final String PREFS = "procinfo_preferences";
    private static final String KEY_ROOT_AUTHORIZED = "root_authorized";
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final long ROOT_CHECK_TIMEOUT_SECONDS = 60L;
    private static final long ROOT_READ_TIMEOUT_SECONDS = 25L;
    private static final String[] SU_CANDIDATES = {
            "/system/xbin/su",
            "/system/bin/su",
            "/sbin/su",
            "/su/bin/su",
            "/vendor/bin/su",
            "/debug_ramdisk/su",
            "/sbin/.magisk/busybox/su",
            "/data/adb/magisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su"
    };

    private final Context context;
    private final SharedPreferences preferences;
    private boolean rootCheckAttempted;
    private String suBinary;

    public RootProcReader(Context context) {
        this.context = context.getApplicationContext();
        this.preferences = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isRootAuthorized() {
        return preferences.getBoolean(KEY_ROOT_AUTHORIZED, false);
    }

    public String readText(String path) throws IOException {
        validatePath(path);

        if (isRootAuthorized()) {
            try {
                return readWithSu(path);
            } catch (IOException e) {
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
            }
        }

        IOException directError;
        try {
            return readDirect(path);
        } catch (IOException e) {
            directError = e;
        }

        if (!rootCheckAttempted) {
            rootCheckAttempted = true;
            if (authorizeRoot()) {
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, true).apply();
                try {
                    return readWithSu(path);
                } catch (IOException e) {
                    preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                    throw new RootRequiredException(e);
                }
            }
        }

        throw new RootRequiredException(directError);
    }

    private String readDirect(String path) throws IOException {
        File file = new File(path);
        try (InputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16 * 1024];
            int total = 0;
            boolean truncated = false;
            int count;
            while ((count = input.read(buffer)) != -1) {
                int remaining = MAX_FILE_BYTES - total;
                if (remaining <= 0) {
                    truncated = true;
                    break;
                }
                int accepted = Math.min(count, remaining);
                output.write(buffer, 0, accepted);
                total += accepted;
                if (accepted < count) {
                    truncated = true;
                    break;
                }
            }
            return decode(output.toByteArray(), truncated);
        } catch (SecurityException e) {
            throw new IOException("Permission denied", e);
        } catch (OutOfMemoryError e) {
            throw new IOException("Insufficient memory", e);
        }
    }

    private String readWithSu(String path) throws IOException {
        String actualPath = mapSelfPath(path);
        CommandResult result = runSuCommand("exec /system/bin/cat " + shellQuote(actualPath), ROOT_READ_TIMEOUT_SECONDS, MAX_FILE_BYTES);
        if (result.exitCode != 0 && !result.truncated) {
            throw new IOException("Root read failed");
        }
        return decode(result.output, result.truncated);
    }

    private boolean authorizeRoot() {
        String binary = findSuBinary();
        if (binary == null) {
            return false;
        }
        try {
            CommandResult result = runSuCommand("/system/bin/id -u", ROOT_CHECK_TIMEOUT_SECONDS, 128);
            if (result.exitCode == 0) {
                String output = new String(result.output, StandardCharsets.UTF_8).trim();
                if ("0".equals(output)) {
                    return true;
                }
            }
        } catch (IOException | SecurityException ignored) {
        }
        return false;
    }

    private String findSuBinary() {
        if (suBinary != null) {
            return suBinary;
        }
        for (String candidate : SU_CANDIDATES) {
            File file = new File(candidate);
            if (file.isFile() && file.canExecute()) {
                suBinary = candidate;
                return suBinary;
            }
        }
        suBinary = "su";
        return suBinary;
    }

    private CommandResult runSuCommand(String command, long timeoutSeconds, int maxBytes) throws IOException {
        Process process;
        try {
            process = new ProcessBuilder(findSuBinary(), "-c", command)
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException | SecurityException e) {
            throw new IOException("su is unavailable", e);
        }

        FutureTask<CommandResult> collector = new FutureTask<>(() -> collectOutput(process, maxBytes));
        Thread readerThread = new Thread(collector, "ProcInfoSuOutput");
        readerThread.setDaemon(true);
        readerThread.start();

        try {
            if (!waitForExit(process, timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroy();
                collector.cancel(true);
                throw new IOException("su command timed out");
            }
            CommandResult output = collector.get(3L, TimeUnit.SECONDS);
            output.exitCode = process.exitValue();
            return output;
        } catch (InterruptedException e) {
            process.destroy();
            collector.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("su command interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            process.destroy();
            collector.cancel(true);
            throw new IOException("Unable to read su output", e);
        }
    }

    private boolean waitForExit(Process process, long timeout, TimeUnit unit) throws InterruptedException {
        long timeoutMillis = unit.toMillis(timeout);
        long deadline = SystemClock.elapsedRealtime() + timeoutMillis;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                process.exitValue();
                return true;
            } catch (IllegalThreadStateException ignored) {
                Thread.sleep(50L);
            }
        }
        try {
            process.exitValue();
            return true;
        } catch (IllegalThreadStateException ignored) {
            return false;
        }
    }

    private CommandResult collectOutput(Process process, int maxBytes) throws IOException {
        CommandResult result = new CommandResult();
        try (InputStream input = process.getInputStream();
             ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 64 * 1024))) {
            byte[] buffer = new byte[8192];
            int count;
            int total = 0;
            while ((count = input.read(buffer)) != -1) {
                int remaining = maxBytes - total;
                if (remaining > 0) {
                    int accepted = Math.min(count, remaining);
                    output.write(buffer, 0, accepted);
                    total += accepted;
                    if (accepted < count) {
                        result.truncated = true;
                        process.destroy();
                        break;
                    }
                } else {
                    result.truncated = true;
                    process.destroy();
                    break;
                }
            }
            result.output = output.toByteArray();
        }
        return result;
    }

    private String decode(byte[] bytes, boolean truncated) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (truncated) {
            text += "\n\n" + context.getString(R.string.content_truncated);
        }
        return text;
    }

    private String mapSelfPath(String path) {
        if ("/proc/self".equals(path)) {
            return "/proc/" + android.os.Process.myPid();
        }
        if (path.startsWith("/proc/self/")) {
            return "/proc/" + android.os.Process.myPid() + path.substring("/proc/self".length());
        }
        return path;
    }

    private String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private void validatePath(String path) throws IOException {
        if (path == null || !path.startsWith("/proc/") || path.contains("\n") || path.contains("\r")) {
            throw new IOException("Invalid proc path");
        }
        String[] segments = path.split("/");
        for (String segment : segments) {
            if ("..".equals(segment)) {
                throw new IOException("Invalid proc path");
            }
        }
    }

    private static final class CommandResult {
        byte[] output = new byte[0];
        int exitCode = -1;
        boolean truncated;
    }

    public static final class RootRequiredException extends IOException {
        private static final long serialVersionUID = 1L;

        RootRequiredException(Throwable cause) {
            super("Root access required", cause);
        }
    }
}
