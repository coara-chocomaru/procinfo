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
                if (!isDirectChild(directory, path)) {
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

    public String read(ProcFileEntry entry) throws IOException {
        return read(entry, true);
    }

    public String read(ProcFileEntry entry, boolean allowRootRequest) throws IOException {
        if (entry == null) {
            throw new IOException("Missing proc entry");
        }
        if ("/proc/kmsg".equals(entry.path)) {
            return context.getString(R.string.read_stream_not_supported);
        }
        if ("/proc/self/auxv".equals(entry.path)) {
            String summary = ProcInfoNative.getProcSelfAuxvSummarySafe();
            if (summary != null && !summary.startsWith("Error")) {
                return summary;
            }
        }
        return reader.readText(entry.path, allowRootRequest);
    }

    public boolean isRootAuthorized() {
        return reader.isRootAuthorized();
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
