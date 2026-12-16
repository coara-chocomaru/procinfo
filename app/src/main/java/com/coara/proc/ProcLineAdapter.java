package com.coara.proc;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ProcLineAdapter extends BaseAdapter implements AutoCloseable {
    private static final int PAGE_SIZE = 16;
    private static final int CACHE_PAGES = 4;
    private static final int MAX_QUEUED_PAGES = 24;

    private final Context context;
    private final ProcContentDocument document;
    private final int lineCount;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final LruCache<Integer, String[]> pages = new LruCache<>(CACHE_PAGES);
    private final Object queueLock = new Object();
    private final ArrayDeque<Integer> pageQueue = new ArrayDeque<>();
    private final Set<Integer> pendingPages = new HashSet<>();
    private final Thread loaderThread;
    private volatile boolean closed;

    public ProcLineAdapter(Context context, ProcContentDocument document, int lineCount) {
        this.context = context;
        this.document = document;
        this.lineCount = lineCount;
        loaderThread = new Thread(this::loadLoop, "ProcInfoLineLoader");
        loaderThread.setDaemon(true);
        loaderThread.start();
    }

    @Override
    public int getCount() {
        return lineCount;
    }

    @Override
    public String getItem(int position) {
        String[] page = pages.get(position / PAGE_SIZE);
        if (page == null) {
            requestPage(position / PAGE_SIZE);
            return "";
        }
        int row = position % PAGE_SIZE;
        return row < page.length ? page[row] : "";
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        TextView textView;
        if (convertView instanceof TextView) {
            textView = (TextView) convertView;
        } else {
            textView = new TextView(context);
            float density = context.getResources().getDisplayMetrics().density;
            int padding = Math.round(8f * density);
            textView.setPadding(padding, padding, padding, padding);
            textView.setTextSize(12f);
            textView.setTypeface(android.graphics.Typeface.MONOSPACE);
            textView.setTextIsSelectable(true);
            textView.setBackgroundResource(android.R.drawable.list_selector_background);
        }

        int pageNumber = position / PAGE_SIZE;
        String[] page = pages.get(pageNumber);
        if (page == null) {
            textView.setText(R.string.line_loading);
            requestPage(pageNumber);
        } else {
            int lineIndex = position % PAGE_SIZE;
            textView.setText(lineIndex < page.length ? page[lineIndex] : "");
        }
        return textView;
    }

    private void requestPage(int pageNumber) {
        if (closed || pages.get(pageNumber) != null) {
            return;
        }
        synchronized (queueLock) {
            if (closed || pages.get(pageNumber) != null || !pendingPages.add(pageNumber)) {
                return;
            }
            while (pageQueue.size() >= MAX_QUEUED_PAGES) {
                Integer discarded = pageQueue.pollFirst();
                if (discarded != null) {
                    pendingPages.remove(discarded);
                }
            }
            pageQueue.offerLast(pageNumber);
            queueLock.notifyAll();
        }
    }

    private void loadLoop() {
        while (!closed) {
            int pageNumber;
            synchronized (queueLock) {
                while (!closed && pageQueue.isEmpty()) {
                    try {
                        queueLock.wait();
                    } catch (InterruptedException e) {
                        if (closed) {
                            return;
                        }
                    }
                }
                if (closed) {
                    return;
                }
                pageNumber = pageQueue.removeFirst();
            }

            String[] lines;
            try {
                int firstLine = pageNumber * PAGE_SIZE;
                List<String> loaded = document.readLines(firstLine, PAGE_SIZE);
                lines = loaded.toArray(new String[0]);
            } catch (IOException | RuntimeException e) {
                int count = Math.min(PAGE_SIZE, Math.max(0, lineCount - pageNumber * PAGE_SIZE));
                lines = new String[count];
                String failure = context.getString(R.string.line_load_failed);
                for (int i = 0; i < lines.length; i++) {
                    lines[i] = failure;
                }
            }

            synchronized (queueLock) {
                pendingPages.remove(pageNumber);
            }
            if (!closed) {
                pages.put(pageNumber, lines);
                mainHandler.post(() -> {
                    if (!closed) {
                        notifyDataSetChanged();
                    }
                });
            }
        }
    }

    @Override
    public void close() {
        synchronized (queueLock) {
            if (closed) {
                return;
            }
            closed = true;
            pageQueue.clear();
            pendingPages.clear();
            queueLock.notifyAll();
        }
        loaderThread.interrupt();
        pages.evictAll();
    }
}
