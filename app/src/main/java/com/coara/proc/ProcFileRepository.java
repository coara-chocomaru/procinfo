package com.coara.proc;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class ProcFileRepository {
    public static final int GROUP_PROC = 0;
    public static final int GROUP_SELF = 1;
    public static final int GROUP_ATTR = 2;

    private static final String[] SCAN_DIRECTORIES = {
            "/proc",
            "/proc/self",
            "/proc/self/attr"
    };

    private final Context context;
    private final RootProcReader reader;

    public ProcFileRepository(Context context) {
        this.context = context.getApplicationContext();
        reader = new RootProcReader(this.context);
        cleanOldCacheFiles();
    }

    public DiscoveryResult discover() {
        Map<String, ProcFileEntry> entries = new LinkedHashMap<>();
        ArrayList<String> unavailableDirectories = new ArrayList<>();

        for (int group = 0; group < SCAN_DIRECTORIES.length; group++) {
            String directory = SCAN_DIRECTORIES[group];
            List<String> paths;
            try {
                paths = reader.listRegularFiles(directory);
            } catch (RootProcReader.RootRequiredException e) {
                unavailableDirectories.add(directory);
                continue;
            } catch (IOException | RuntimeException e) {
                unavailableDirectories.add(directory);
                continue;
            }

            for (String path : paths) {
                if ("/proc/kmsg".equals(path) || !isDirectChild(directory, path)) {
                    continue;
                }
                entries.put(path, new ProcFileEntry(path, group));
            }
        }

        ArrayList<ProcFileEntry> result = new ArrayList<>(entries.values());
        Collections.sort(result, Comparator
                .comparingInt((ProcFileEntry entry) -> entry.group)
                .thenComparing(entry -> entry.name.toLowerCase(Locale.ROOT))
                .thenComparing(entry -> entry.name));
        return new DiscoveryResult(result, unavailableDirectories);
    }

    public ProcContentDocument open(ProcFileEntry entry, File cacheDirectory) throws IOException {
        return open(entry, cacheDirectory, true);
    }

    public ProcContentDocument open(ProcFileEntry entry, File cacheDirectory, boolean allowRootRequest) throws IOException {
        if (entry == null || "/proc/kmsg".equals(entry.path)) {
            throw new IOException("Invalid proc entry");
        }
        if (!cacheDirectory.exists() && !cacheDirectory.mkdirs() && !cacheDirectory.isDirectory()) {
            throw new IOException("Unable to create cache directory");
        }
        File contentFile = File.createTempFile("procinfo_content_", ".txt", cacheDirectory);
        File indexFile = File.createTempFile("procinfo_index_", ".idx", cacheDirectory);
        boolean complete = false;
        try {
            RootProcReader.TransferResult result;
            if ("/proc/self/auxv".equals(entry.path)) {
                String summary = ProcInfoNative.getProcSelfAuxvSummarySafe();
                if (summary != null && !summary.startsWith("Error")) {
                    try (java.io.OutputStream output = new java.io.BufferedOutputStream(new java.io.FileOutputStream(contentFile))) {
                        output.write(summary.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    result = indexExistingText(contentFile, indexFile);
                } else {
                    result = reader.readToFiles(entry.path, contentFile, indexFile, allowRootRequest);
                }
            } else {
                result = reader.readToFiles(entry.path, contentFile, indexFile, allowRootRequest);
            }
            ProcContentDocument document = new ProcContentDocument(contentFile, indexFile,
                    result.byteCount, result.lineCount);
            complete = true;
            return document;
        } finally {
            if (!complete) {
                contentFile.delete();
                indexFile.delete();
            }
        }
    }

    public RootProcReader.TransferResult readToFile(ProcFileEntry entry, File destination, boolean allowRootRequest) throws IOException {
        if (entry == null || "/proc/kmsg".equals(entry.path)) {
            throw new IOException("Invalid proc entry");
        }
        return reader.readToFile(entry.path, destination, allowRootRequest);
    }

    public boolean isRootAuthorized() {
        return reader.isRootAuthorized();
    }

    private RootProcReader.TransferResult indexExistingText(File contentFile, File indexFile) throws IOException {
        File indexedContent = File.createTempFile("procinfo_index_source_", ".tmp", contentFile.getParentFile());
        try {
            RootProcReader.TransferResult result = reader.indexExistingFile(contentFile, indexedContent, indexFile);
            if (!contentFile.delete() || !indexedContent.renameTo(contentFile)) {
                throw new IOException("Unable to finalize indexed content");
            }
            return result;
        } finally {
            indexedContent.delete();
        }
    }

    private void cleanOldCacheFiles() {
        File[] files = context.getCacheDir().listFiles();
        if (files == null) {
            return;
        }
        long cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L;
        for (File file : files) {
            String name = file.getName();
            if ((name.startsWith("procinfo_content_") || name.startsWith("procinfo_index_")
                    || name.startsWith("procinfo_index_source_")) && file.lastModified() < cutoff) {
                file.delete();
            }
        }
    }

    private boolean isDirectChild(String directory, String path) {
        if (path == null || !path.startsWith(directory + "/")) {
            return false;
        }
        String name = path.substring(directory.length() + 1);
        return !name.isEmpty() && name.indexOf('/') < 0 && !".".equals(name) && !"..".equals(name);
    }

    public static final class DiscoveryResult {
        public final List<ProcFileEntry> entries;
        public final List<String> unavailableDirectories;

        DiscoveryResult(List<ProcFileEntry> entries, List<String> unavailableDirectories) {
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.unavailableDirectories = Collections.unmodifiableList(new ArrayList<>(unavailableDirectories));
        }
    }

    public static final class ProcFileEntry {
        public final String path;
        public final String name;
        public final int group;

        ProcFileEntry(String path, int group) {
            this.path = path;
            this.name = new File(path).getName();
            this.group = group;
        }
    }
}
