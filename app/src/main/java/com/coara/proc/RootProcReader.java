package com.coara.proc;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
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
    private static final int MAX_LIST_BYTES = 512 * 1024;
    private static final long ROOT_CHECK_TIMEOUT_SECONDS = 60L;
    private static final long ROOT_READ_TIMEOUT_SECONDS = 600L;
    private static final long ROOT_RETRY_COOLDOWN_MS = 15000L;
    private static final int BUFFER_SIZE = 32 * 1024;
    private static final int MAX_DISPLAY_ROW_BYTES = 16 * 1024;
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

    private final SharedPreferences preferences;
    private long lastRootAttemptElapsed;
    private String suBinary;

    public RootProcReader(Context context) {
        Context applicationContext = context.getApplicationContext();
        preferences = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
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

    public TransferResult readToFiles(String path, File contentFile, File indexFile, boolean allowRootRequest) throws IOException {
        validatePath(path);
        if (contentFile == null || indexFile == null) {
            throw new IOException("Missing output file");
        }

        boolean previousRootReadFailed = false;
        if (isRootAuthorized()) {
            try {
                return readWithSu(path, contentFile, indexFile);
            } catch (ProcEntryReadException e) {
                deleteQuietly(contentFile);
                deleteQuietly(indexFile);
                try {
                    return readDirect(path, contentFile, indexFile);
                } catch (IOException directError) {
                    throw new IOException("The proc entry is unavailable through root and direct access", directError);
                }
            } catch (IOException e) {
                deleteQuietly(contentFile);
                deleteQuietly(indexFile);
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
                previousRootReadFailed = true;
            }
        }

        IOException directError;
        try {
            return readDirect(path, contentFile, indexFile);
        } catch (IOException e) {
            directError = e;
            deleteQuietly(contentFile);
            deleteQuietly(indexFile);
        }

        if (allowRootRequest && !previousRootReadFailed && authorizeRoot(true)) {
            preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, true).apply();
            try {
                return readWithSu(path, contentFile, indexFile);
            } catch (ProcEntryReadException e) {
                deleteQuietly(contentFile);
                deleteQuietly(indexFile);
                throw e;
            } catch (IOException e) {
                deleteQuietly(contentFile);
                deleteQuietly(indexFile);
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
                throw new RootRequiredException(e);
            }
        }

        throw new RootRequiredException(directError);
    }

    public TransferResult indexExistingFile(File source, File destination, File indexFile) throws IOException {
        if (source == null || destination == null || indexFile == null) {
            throw new IOException("Missing index input");
        }
        try (InputStream input = new FileInputStream(source)) {
            return transfer(input, destination, indexFile);
        }
    }

    public TransferResult readToFile(String path, File destination, boolean allowRootRequest) throws IOException {
        validatePath(path);
        if (destination == null) {
            throw new IOException("Missing output file");
        }

        boolean previousRootReadFailed = false;
        if (isRootAuthorized()) {
            try {
                return readWithSu(path, destination, null);
            } catch (ProcEntryReadException e) {
                deleteQuietly(destination);
                try {
                    return readDirect(path, destination, null);
                } catch (IOException directError) {
                    throw new IOException("The proc entry is unavailable through root and direct access", directError);
                }
            } catch (IOException e) {
                deleteQuietly(destination);
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
                previousRootReadFailed = true;
            }
        }

        IOException directError;
        try {
            return readDirect(path, destination, null);
        } catch (IOException e) {
            directError = e;
            deleteQuietly(destination);
        }

        if (allowRootRequest && !previousRootReadFailed && authorizeRoot(true)) {
            preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, true).apply();
            try {
                return readWithSu(path, destination, null);
            } catch (ProcEntryReadException e) {
                deleteQuietly(destination);
                throw e;
            } catch (IOException e) {
                deleteQuietly(destination);
                preferences.edit().putBoolean(KEY_ROOT_AUTHORIZED, false).apply();
                lastRootAttemptElapsed = SystemClock.elapsedRealtime();
                throw new RootRequiredException(e);
            }
        }

        throw new RootRequiredException(directError);
    }

    private TransferResult readDirect(String path, File destination, File indexFile) throws IOException {
        try (InputStream input = new FileInputStream(path)) {
            return transfer(input, destination, indexFile);
        } catch (SecurityException e) {
            throw new IOException("Permission denied", e);
        }
    }

    private TransferResult readWithSu(String path, File destination, File indexFile) throws IOException {
        String actualPath = mapSelfPath(path);
        String command = "exec cat " + shellQuote(actualPath) + " 2>/dev/null";
        return runSuStream(command, destination, indexFile);
    }

    private TransferResult runSuStream(String command, File destination, File indexFile) throws IOException {
        java.lang.Process process;
        try {
            process = new ProcessBuilder(findSuBinary(), "-c", command)
                    .redirectErrorStream(false)
                    .start();
            process.getOutputStream().close();
        } catch (IOException | SecurityException e) {
            throw new IOException("su is unavailable", e);
        }

        FutureTask<TransferResult> collector = new FutureTask<>(() -> {
            try (InputStream input = process.getInputStream()) {
                return transfer(input, destination, indexFile);
            }
        });
        FutureTask<Void> errorCollector = new FutureTask<>(() -> {
            drainErrorStream(process.getErrorStream());
            return null;
        });
        Thread readerThread = new Thread(collector, "ProcInfoRootStream");
        Thread errorThread = new Thread(errorCollector, "ProcInfoRootErrorStream");
        readerThread.setDaemon(true);
        errorThread.setDaemon(true);
        readerThread.start();
        errorThread.start();

        try {
            if (!waitForStreamExit(process, collector, ROOT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroy();
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                collector.cancel(true);
                errorCollector.cancel(true);
                throw new IOException("Root proc read timed out");
            }
            TransferResult result = collector.get();
            errorCollector.get(3L, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                throw new ProcEntryReadException();
            }
            return result;
        } catch (InterruptedException e) {
            process.destroy();
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            collector.cancel(true);
            errorCollector.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Root proc read interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            process.destroy();
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            collector.cancel(true);
            errorCollector.cancel(true);
            throw new IOException("Unable to stream root proc data", e);
        } finally {
            if (!hasExited(process)) {
                process.destroy();
            }
        }
    }

    private void drainErrorStream(InputStream input) throws IOException {
        try (InputStream error = input) {
            byte[] buffer = new byte[4096];
            while (error.read(buffer) != -1) {
            }
        }
    }

    private TransferResult transfer(InputStream input, File destination, File indexFile) throws IOException {
        File parent = destination.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Unable to create cache directory");
        }

        if (indexFile == null) {
            try (OutputStream output = new BufferedOutputStream(new FileOutputStream(destination, false), BUFFER_SIZE)) {
                long bytes = copyStream(input, output);
                output.flush();
                return new TransferResult(bytes, -1L);
            }
        }

        File indexParent = indexFile.getParentFile();
        if (indexParent != null && !indexParent.exists() && !indexParent.mkdirs() && !indexParent.isDirectory()) {
            throw new IOException("Unable to create index directory");
        }

        long totalBytes = 0L;
        long rowCount = 0L;
        long lastRowStart = -1L;
        long rowBytes = 0L;
        int utf8Continuation = 0;
        boolean started = false;
        boolean splitPending = false;
        byte[] buffer = new byte[BUFFER_SIZE];

        try (OutputStream output = new BufferedOutputStream(new FileOutputStream(destination, false), BUFFER_SIZE);
             DataOutputStream indexOutput = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(indexFile, false), 8192))) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
                for (int i = 0; i < count; i++) {
                    int value = buffer[i] & 0xff;
                    if (!started) {
                        indexOutput.writeLong(0L);
                        rowCount = 1L;
                        lastRowStart = 0L;
                        started = true;
                    }

                    if (value == 10) {
                        indexOutput.writeLong(totalBytes + 1L);
                        rowCount++;
                        lastRowStart = totalBytes + 1L;
                        rowBytes = 0L;
                        utf8Continuation = 0;
                        splitPending = false;
                    } else {
                        if (splitPending && utf8Continuation == 0) {
                            indexOutput.writeLong(totalBytes);
                            rowCount++;
                            lastRowStart = totalBytes;
                            rowBytes = 0L;
                            splitPending = false;
                        }

                        if ((value & 0x80) == 0) {
                            utf8Continuation = 0;
                        } else if ((value & 0xc0) == 0x80) {
                            if (utf8Continuation > 0) {
                                utf8Continuation--;
                            }
                        } else if ((value & 0xe0) == 0xc0) {
                            utf8Continuation = 1;
                        } else if ((value & 0xf0) == 0xe0) {
                            utf8Continuation = 2;
                        } else if ((value & 0xf8) == 0xf0) {
                            utf8Continuation = 3;
                        } else {
                            utf8Continuation = 0;
                        }
                        rowBytes++;
                        if (rowBytes >= MAX_DISPLAY_ROW_BYTES && utf8Continuation == 0) {
                            splitPending = true;
                        }
                    }
                    totalBytes++;
                }
            }
            output.flush();
            indexOutput.flush();
        }

        if (started && lastRowStart == totalBytes) {
            try (RandomAccessFile index = new RandomAccessFile(indexFile, "rw")) {
                index.setLength(Math.max(0L, (rowCount - 1L) * 8L));
            }
            rowCount--;
        }

        return new TransferResult(totalBytes, rowCount);
    }

    private long copyStream(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long total = 0L;
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
            total += count;
        }
        return total;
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
            return result.exitCode == 0 && "0".equals(new String(result.output, StandardCharsets.UTF_8).trim());
        } catch (IOException | SecurityException ignored) {
            return false;
        }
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
                    .redirectErrorStream(false)
                    .start();
            process.getOutputStream().close();
        } catch (IOException | SecurityException e) {
            throw new IOException("su is unavailable", e);
        }

        FutureTask<CommandResult> collector = new FutureTask<>(() -> collectOutput(process, maxBytes));
        FutureTask<Void> errorCollector = new FutureTask<>(() -> {
            drainErrorStream(process.getErrorStream());
            return null;
        });
        Thread readerThread = new Thread(collector, "ProcInfoSuControl");
        Thread errorThread = new Thread(errorCollector, "ProcInfoSuControlError");
        readerThread.setDaemon(true);
        errorThread.setDaemon(true);
        readerThread.start();
        errorThread.start();

        try {
            if (!waitForExit(process, timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroy();
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                collector.cancel(true);
                errorCollector.cancel(true);
                throw new IOException("su command timed out");
            }
            CommandResult output = collector.get(3L, TimeUnit.SECONDS);
            errorCollector.get(3L, TimeUnit.SECONDS);
            output.exitCode = process.exitValue();
            return output;
        } catch (InterruptedException e) {
            process.destroy();
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            collector.cancel(true);
            errorCollector.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("su command interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            process.destroy();
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            collector.cancel(true);
            errorCollector.cancel(true);
            throw new IOException("Unable to read su output", e);
        } finally {
            if (!hasExited(process)) {
                process.destroy();
            }
        }
    }

    private CommandResult collectOutput(java.lang.Process process, int maxBytes) throws IOException {
        CommandResult result = new CommandResult();
        try (InputStream input = process.getInputStream();
             ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 8192))) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int count;
            while ((count = input.read(buffer)) != -1) {
                int accepted = Math.min(count, Math.max(0, maxBytes - total));
                if (accepted > 0) {
                    output.write(buffer, 0, accepted);
                    total += accepted;
                }
                if (accepted < count || total >= maxBytes) {
                    result.truncated = accepted < count;
                    process.destroy();
                    break;
                }
            }
            result.output = output.toByteArray();
        }
        return result;
    }

    private boolean hasExited(java.lang.Process process) {
        try {
            process.exitValue();
            return true;
        } catch (IllegalThreadStateException ignored) {
            return false;
        }
    }

    private boolean waitForStreamExit(java.lang.Process process, FutureTask<?> collector,
                                      long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + unit.toMillis(timeout);
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                process.exitValue();
                return true;
            } catch (IllegalThreadStateException ignored) {
            }
            if (collector.isDone()) {
                long finishDeadline = SystemClock.elapsedRealtime() + 3000L;
                while (SystemClock.elapsedRealtime() < finishDeadline) {
                    try {
                        process.exitValue();
                        return true;
                    } catch (IllegalThreadStateException ignored) {
                        Thread.sleep(50L);
                    }
                }
                process.destroy();
                return waitForExit(process, 3L, TimeUnit.SECONDS);
            }
            Thread.sleep(100L);
        }
        try {
            process.exitValue();
            return true;
        } catch (IllegalThreadStateException ignored) {
            return false;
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
                Thread.sleep(100L);
            }
        }
        try {
            process.exitValue();
            return true;
        } catch (IllegalThreadStateException ignored) {
            return false;
        }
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
        if (path == null || "/proc/kmsg".equals(path) || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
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

    private void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            file.delete();
        }
    }

    private void closeQuietly(InputStream input) {
        try {
            input.close();
        } catch (IOException ignored) {
        }
    }

    private static final class CommandResult {
        byte[] output = new byte[0];
        int exitCode = -1;
        boolean truncated;
    }

    public static final class TransferResult {
        public final long byteCount;
        public final long lineCount;

        TransferResult(long byteCount, long lineCount) {
            this.byteCount = byteCount;
            this.lineCount = lineCount;
        }
    }

    private static final class ProcEntryReadException extends IOException {
        private static final long serialVersionUID = 1L;

        ProcEntryReadException() {
            super("The proc entry could not be read with root access");
        }
    }

    public static final class RootRequiredException extends IOException {
        private static final long serialVersionUID = 1L;

        RootRequiredException(Throwable cause) {
            super("Root access required", cause);
        }
    }
}
