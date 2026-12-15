package com.coara.proc;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class RootProcReader {
    private static final String PREFS = "procinfo_preferences";
    private static final String KEY_ROOT_AUTHORIZED = "root_authorized";
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_LIST_BYTES = 256 * 1024;
    private static final long ROOT_CHECK_TIMEOUT_SECONDS = 60L;
    private static final long ROOT_READ_TIMEOUT_SECONDS = 25L;
    private static final long ROOT_RETRY_COOLDOWN_MS = 15000L;
    private static final String[] ALLOWED_DIRECTORIES = {
            "/proc",
            "/proc/self",
            "/proc/self/attr"
    };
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
    private long lastRootAttemptElapsed;
    private String suBinary;

    public RootProcReader(Context context) {
        this.context = context.getApplicationContext();
        this.preferences = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isRootAuthorized() {
        return preferences.getBoolean(KEY_ROOT_AUTHORIZED, false);
    }

    public List<String> listRegularFiles(String directory) throws IOException {
        validateDirectory(directory);

        if (isRootAuthorized()) {
            try {
                return listWithSu(directory);
            } catch (IOException e) {
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
            }
        }

        String[] nativePaths = ProcInfoNative.listRegularFilesSafe(directory);
        if (nativePaths != null) {
            return toList(nativePaths);
        }

        List<String> javaPaths = listWithJava(directory);
        if (javaPaths != null) {
            return javaPaths;
        }

        if (authorizeRoot(false)) {
            preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, true).apply();
            try {
                return listWithSu(directory);
            } catch (IOException e) {
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
                throw new RootRequiredException(e);
            }
        }

        throw new RootRequiredException(null);
    }

    public String readText(String path) throws IOException {
        return readText(path, true);
    }

    public String readText(String path, boolean allowRootRequest) throws IOException {
        validatePath(path);
        boolean previousRootReadFailed = false;

        if (isRootAuthorized()) {
            try {
                return readWithSu(path);
            } catch (ProcEntryReadException e) {
                throw e;
            } catch (IOException e) {
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
                previousRootReadFailed = true;
            }
        }

        IOException directError;
        try {
            return readDirect(path);
        } catch (IOException e) {
            directError = e;
        }

        if (allowRootRequest && !previousRootReadFailed && authorizeRoot(true)) {
            preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, true).apply();
            try {
                return readWithSu(path);
            } catch (ProcEntryReadException e) {
                throw e;
            } catch (IOException e) {
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
                throw new RootRequiredException(e);
            }
        }

        throw new RootRequiredException(directError);
    }

    private List<String> listWithSu(String directory) throws IOException {
        String actualDirectory = mapSelfPath(directory);
        String quotedDirectory = shellQuote(actualDirectory);
        String command = "for f in " + quotedDirectory + "/* "
                + quotedDirectory + "/.[!.]* "
                + quotedDirectory + "/..?*; do "
                + "if [ -f \"$f\" ] && [ ! -d \"$f\" ]; then printf '%s\\n' \"$f\"; fi; "
                + "done 2>/dev/null";
        CommandResult result = runSuCommand(command, ROOT_READ_TIMEOUT_SECONDS, MAX_LIST_BYTES);
        if (result.exitCode != 0 && result.output.length == 0) {
            throw new IOException("Root directory listing failed");
        }

        ArrayList<String> paths = new ArrayList<>();
        String output = new String(result.output, StandardCharsets.UTF_8);
        String prefix = actualDirectory + "/";
        for (String line : output.split("\\n")) {
            String actualPath = line.trim();
            if (!actualPath.startsWith(prefix)) {
                continue;
            }
            String name = actualPath.substring(prefix.length());
            if (name.isEmpty() || name.indexOf('/') >= 0 || ".".equals(name) || "..".equals(name)) {
                continue;
            }
            paths.add(directory + "/" + name);
        }
        return paths;
    }

    private List<String> listWithJava(String directory) {
        File base = new File(directory);
        File[] children;
        try {
            children = base.listFiles();
        } catch (SecurityException e) {
            return null;
        }
        if (children == null) {
            return null;
        }

        ArrayList<String> paths = new ArrayList<>(children.length);
        for (File child : children) {
            try {
                if (!child.isDirectory()) {
                    paths.add(child.getAbsolutePath());
                }
            } catch (SecurityException ignored) {
                paths.add(child.getAbsolutePath());
            }
        }
        return paths;
    }

    private List<String> toList(String[] paths) {
        ArrayList<String> result = new ArrayList<>(paths.length);
        for (String path : paths) {
            if (path != null && !path.isEmpty()) {
                result.add(path);
            }
        }
        return result;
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
        String command = "exec /system/bin/cat " + shellQuote(actualPath) + " 2>/dev/null";
        CommandResult result = runSuCommand(command, ROOT_READ_TIMEOUT_SECONDS, MAX_FILE_BYTES);
        if (result.exitCode != 0 && !result.truncated) {
            throw new ProcEntryReadException();
        }
        return decode(result.output, result.truncated);
    }

    private boolean authorizeRoot(boolean interactiveRetry) {
        if (isRootAuthorized()) {
            return true;
        }
        long now = SystemClock.elapsedRealtime();
        if (!interactiveRetry && lastRootAttemptElapsed != 0L
                && now - lastRootAttemptElapsed < ROOT_RETRY_COOLDOWN_MS) {
            return false;
        }
        lastRootAttemptElapsed = now;
        try {
            CommandResult result = runSuCommand("/system/bin/id -u 2>/dev/null", ROOT_CHECK_TIMEOUT_SECONDS, 128);
            if (result.exitCode == 0) {
                String output = new String(result.output, StandardCharsets.UTF_8).trim();
                return "0".equals(output);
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
            try {
                if (file.isFile() && file.canExecute()) {
                    suBinary = candidate;
                    return suBinary;
                }
            } catch (SecurityException ignored) {
            }
        }
        suBinary = "su";
        return suBinary;
    }

    private CommandResult runSuCommand(String command, long timeoutSeconds, int maxBytes) throws IOException {
        java.lang.Process process;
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

    private boolean waitForExit(java.lang.Process process, long timeout, TimeUnit unit) throws InterruptedException {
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

    private CommandResult collectOutput(java.lang.Process process, int maxBytes) throws IOException {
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
        String pidPath = "/proc/" + Process.myPid();
        if ("/proc/self".equals(path)) {
            return pidPath;
        }
        if (path.startsWith("/proc/self/")) {
            return pidPath + path.substring("/proc/self".length());
        }
        return path;
    }

    private String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private void validateDirectory(String directory) throws IOException {
        for (String allowed : ALLOWED_DIRECTORIES) {
            if (allowed.equals(directory)) {
                return;
            }
        }
        throw new IOException("Invalid proc directory");
    }

    private void validatePath(String path) throws IOException {
        if (path == null || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            throw new IOException("Invalid proc path");
        }
        for (String directory : ALLOWED_DIRECTORIES) {
            String prefix = directory + "/";
            if (path.startsWith(prefix)) {
                String name = path.substring(prefix.length());
                if (!name.isEmpty() && name.indexOf('/') < 0 && !".".equals(name) && !"..".equals(name)) {
                    return;
                }
            }
        }
        throw new IOException("Invalid proc path");
    }

    private static final class ProcEntryReadException extends IOException {
        private static final long serialVersionUID = 1L;

        ProcEntryReadException() {
            super("The proc entry could not be read with root access");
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
