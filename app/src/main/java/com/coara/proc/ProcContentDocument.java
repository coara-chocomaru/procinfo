package com.coara.proc;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class ProcContentDocument implements AutoCloseable {
    private final File contentFile;
    private final File indexFile;
    private final long byteCount;
    private final long lineCount;
    private volatile boolean closed;

    ProcContentDocument(File contentFile, File indexFile, long byteCount, long lineCount) {
        this.contentFile = contentFile;
        this.indexFile = indexFile;
        this.byteCount = byteCount;
        this.lineCount = lineCount;
    }

    public File getContentFile() {
        return contentFile;
    }

    public long getByteCount() {
        return byteCount;
    }

    public long getLineCount() {
        return lineCount;
    }

    public int getAdapterCount() throws IOException {
        if (lineCount > Integer.MAX_VALUE) {
            throw new IOException("The number of display rows exceeds the Android list limit");
        }
        return (int) lineCount;
    }

    public List<String> readLines(int firstLine, int requestedCount) throws IOException {
        if (closed) {
            throw new IOException("Content document is closed");
        }
        if (firstLine < 0 || requestedCount < 0 || firstLine >= lineCount) {
            return new ArrayList<>();
        }

        int count = (int) Math.min((long) requestedCount, lineCount - firstLine);
        ArrayList<String> result = new ArrayList<>(count);
        try (RandomAccessFile content = new RandomAccessFile(contentFile, "r");
             RandomAccessFile index = new RandomAccessFile(indexFile, "r")) {
            for (int i = 0; i < count; i++) {
                long rowIndex = (long) firstLine + i;
                long start = readOffset(index, rowIndex);
                long end = rowIndex + 1L < lineCount ? readOffset(index, rowIndex + 1L) : byteCount;
                if (end < start || end > byteCount) {
                    throw new IOException("Invalid content index");
                }
                boolean newlineTerminated = false;
                if (end > start) {
                    content.seek(end - 1L);
                    if (content.read() == 10) {
                        end--;
                        newlineTerminated = true;
                    }
                }
                long length = end - start;
                if (newlineTerminated && length > 0L) {
                    content.seek(end - 1L);
                    if (content.read() == 13) {
                        length--;
                    }
                }
                if (length > 16 * 1024L + 4L) {
                    throw new IOException("Invalid display row size");
                }
                byte[] bytes = new byte[(int) length];
                if (length > 0L) {
                    content.seek(start);
                    content.readFully(bytes);
                }
                result.add(new String(bytes, StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    public String readAllText(long maximumBytes) throws IOException {
        if (closed) {
            throw new IOException("Content document is closed");
        }
        if (byteCount > maximumBytes || byteCount > Integer.MAX_VALUE) {
            throw new ContentTooLargeException(byteCount);
        }
        byte[] bytes = new byte[(int) byteCount];
        try (RandomAccessFile input = new RandomAccessFile(contentFile, "r")) {
            input.readFully(bytes);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private long readOffset(RandomAccessFile index, long row) throws IOException {
        long position = row * 8L;
        if (position < 0L || position + 8L > index.length()) {
            throw new IOException("Missing content index entry");
        }
        index.seek(position);
        return index.readLong();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (contentFile.exists()) {
            contentFile.delete();
        }
        if (indexFile.exists()) {
            indexFile.delete();
        }
    }

    public static final class ContentTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;
        public final long byteCount;

        ContentTooLargeException(long byteCount) {
            super("Content is too large to copy to the clipboard in one operation");
            this.byteCount = byteCount;
        }
    }
}
