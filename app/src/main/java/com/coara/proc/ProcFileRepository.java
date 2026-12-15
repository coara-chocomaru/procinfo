package com.coara.proc;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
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

    private static final String[] EXCLUDED_PATHS = {
            "/proc/kcore",
            "/proc/kmsg",
            "/proc/keys",
            "/proc/sysrq-trigger",
            "/proc/self/mem",
            "/proc/pagemap",
            "/proc/kpagecount",
            "/proc/kpageflags",
            "/proc/kpagecgroup",
            "/proc/self/pagemap",
            "/proc/self/clear_refs",
            "/proc/timer_list"
    };

    private final RootProcReader reader;

    public ProcFileRepository(Context context) {
        reader = new RootProcReader(context);
    }

    public List<ProcFileEntry> discover() {
        Map<String, ProcFileEntry> entries = new LinkedHashMap<>();
        for (int group = 0; group < SCAN_DIRECTORIES.length; group++) {
            File directory = new File(SCAN_DIRECTORIES[group]);
            File[] children;
            try {
                children = directory.listFiles();
            } catch (SecurityException e) {
                children = null;
            }
            if (children == null) {
                continue;
            }
            for (File child : children) {
                try {
                    String path = child.getAbsolutePath();
                    if (isExcluded(path) || child.isDirectory() || !child.isFile()) {
                        continue;
                    }
                    entries.put(path, new ProcFileEntry(path, group));
                } catch (SecurityException ignored) {
                }
            }
        }

        ArrayList<ProcFileEntry> result = new ArrayList<>(entries.values());
        Collections.sort(result, Comparator
                .comparingInt((ProcFileEntry entry) -> entry.group)
                .thenComparing(entry -> entry.name.toLowerCase(java.util.Locale.ROOT)));
        return result;
    }

    public String read(ProcFileEntry entry) throws IOException {
        if (entry == null) {
            throw new IOException("Missing proc entry");
        }
        if ("/proc/self/auxv".equals(entry.path)) {
            String summary = ProcInfoNative.getProcSelfAuxvSummarySafe();
            if (summary != null && !summary.startsWith("Error")) {
                return summary;
            }
        }
        return reader.readText(entry.path);
    }

    public boolean isRootAuthorized() {
        return reader.isRootAuthorized();
    }

    private boolean isExcluded(String path) {
        for (String excluded : EXCLUDED_PATHS) {
            if (excluded.equals(path)) {
                return true;
            }
        }
        return false;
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
