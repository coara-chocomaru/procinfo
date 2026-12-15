package com.coara.proc;

public final class ProcInfoNative {
    private static final boolean LIBRARY_LOADED;

    static {
        boolean loaded;
        try {
            System.loadLibrary("proc");
            loaded = true;
        } catch (LinkageError e) {
            loaded = false;
        }
        LIBRARY_LOADED = loaded;
    }

    private ProcInfoNative() {
    }

    public static String getProcSelfAuxvSummarySafe() {
        if (!LIBRARY_LOADED) {
            return null;
        }
        try {
            return getProcSelfAuxvSummary();
        } catch (LinkageError e) {
            return null;
        }
    }

    private static native String getProcSelfAuxvSummary();
}
