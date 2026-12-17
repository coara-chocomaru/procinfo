package com.coara.proc;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.coara.proc.databinding.ActivityMainBinding;
import com.coara.proc.databinding.DialogLoadingBinding;
import com.coara.proc.databinding.DialogProcInfoBinding;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class MainActivity extends Activity {
    private static final String PREFS = "procinfo_preferences";
    private static final String KEY_LANGUAGE = "language";
    private static final int REQUEST_STORAGE_PERMISSION = 1101;
    private static final int BUFFER_SIZE = 32 * 1024;
    private static final long MAX_SCREENSHOT_PIXELS = 2L * 1024L * 1024L;
    private static final long MAX_CLIPBOARD_BYTES = 1024L * 1024L;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ProcInfoWorker");
        thread.setDaemon(true);
        return thread;
    });

    private ActivityMainBinding binding;
    private ProcFileRepository repository;
    private AlertDialog loadingDialog;
    private List<ProcFileRepository.ProcFileEntry> allEntries = new ArrayList<>();
    private List<String> unavailableDirectories = new ArrayList<>();
    private DialogSession currentDialogSession;
    private Runnable pendingStorageAction;
    private boolean busy;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(applyLanguage(newBase));
    }

    private static Context applyLanguage(Context base) {
        SharedPreferences preferences = base.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String language = preferences.getString(KEY_LANGUAGE, "system");
        if ("ja".equals(language) || "en".equals(language)) {
            android.content.res.Configuration configuration = new android.content.res.Configuration(base.getResources().getConfiguration());
            configuration.setLocale(Locale.forLanguageTag(language));
            return base.createConfigurationContext(configuration);
        }
        return base;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        repository = new ProcFileRepository(this);

        binding.btnRefresh.setOnClickListener(view -> refreshEntries());
        binding.btnExportAll.setOnClickListener(view -> runWithStoragePermission(this::exportAllProcInfo));
        binding.btnLanguage.setOnClickListener(view -> showLanguageDialog());
        binding.editSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence value, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence value, int start, int before, int count) {
                renderEntries(value == null ? "" : value.toString());
            }

            @Override
            public void afterTextChanged(android.text.Editable value) {
            }
        });

        refreshEntries();
    }

    private void refreshEntries() {
        if (busy) {
            return;
        }
        setBusy(true);
        showLoadingDialog(getString(R.string.loading_refresh));
        executor.execute(() -> {
            ProcFileRepository.DiscoveryResult discovered;
            try {
                discovered = repository.discover();
            } catch (RuntimeException | OutOfMemoryError e) {
                discovered = new ProcFileRepository.DiscoveryResult(new ArrayList<>(), new ArrayList<>());
            }
            List<ProcFileRepository.ProcFileEntry> result = discovered.entries;
            List<String> unavailable = discovered.unavailableDirectories;
            postToUi(() -> {
                allEntries = new ArrayList<>(result);
                unavailableDirectories = new ArrayList<>(unavailable);
                renderEntries(binding.editSearch.getText().toString());
                setBusy(false);
                dismissLoadingDialog();
                updateStatus();
            });
        });
    }

    private void renderEntries(String query) {
        if (binding == null) {
            return;
        }
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        binding.procListContainer.removeAllViews();
        int visibleCount = 0;

        int[] groups = {
                ProcFileRepository.GROUP_PROC,
                ProcFileRepository.GROUP_SELF,
                ProcFileRepository.GROUP_ATTR
        };
        int[] groupNames = {
                R.string.group_proc,
                R.string.group_self,
                R.string.group_attr
        };
        int[] groupDescriptions = {
                R.string.group_proc_description,
                R.string.group_self_description,
                R.string.group_attr_description
        };

        for (int groupIndex = 0; groupIndex < groups.length; groupIndex++) {
            ArrayList<ProcFileRepository.ProcFileEntry> groupEntries = new ArrayList<>();
            for (ProcFileRepository.ProcFileEntry entry : allEntries) {
                if (entry.group == groups[groupIndex]
                        && (normalizedQuery.isEmpty()
                        || entry.path.toLowerCase(Locale.ROOT).contains(normalizedQuery))) {
                    groupEntries.add(entry);
                }
            }
            if (groupEntries.isEmpty()) {
                continue;
            }

            TextView heading = new TextView(this);
            heading.setText(getString(groupNames[groupIndex]));
            heading.setTextSize(18f);
            heading.setTypeface(null, android.graphics.Typeface.BOLD);
            heading.setPadding(0, dp(18), 0, dp(2));
            binding.procListContainer.addView(heading);

            TextView description = new TextView(this);
            description.setText(getString(groupDescriptions[groupIndex]));
            description.setTextSize(12f);
            description.setPadding(0, 0, 0, dp(6));
            binding.procListContainer.addView(description);

            for (ProcFileRepository.ProcFileEntry entry : groupEntries) {
                Button item = new Button(this);
                item.setAllCaps(false);
                item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                item.setText(getString(R.string.entry_row_format, entry.name, entry.path));
                item.setTextSize(13f);
                item.setMinHeight(dp(52));
                item.setPadding(dp(12), dp(8), dp(12), dp(8));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                params.bottomMargin = dp(5);
                binding.procListContainer.addView(item, params);
                item.setOnClickListener(view -> showProcInfo(entry));
                visibleCount++;
            }
        }

        binding.txtEmpty.setVisibility(visibleCount == 0 ? View.VISIBLE : View.GONE);
        binding.txtEmpty.setText(normalizedQuery.isEmpty()
                ? getString(R.string.status_empty)
                : getString(R.string.status_no_search_results));
        binding.btnExportAll.setEnabled(!busy && !allEntries.isEmpty());
        String status = getString(R.string.status_count, visibleCount, allEntries.size());
        if (!unavailableDirectories.isEmpty()) {
            status += "\n" + getString(R.string.status_partial_discovery,
                    android.text.TextUtils.join(", ", unavailableDirectories));
        }
        binding.txtStatus.setText(status);
    }

    private void updateStatus() {
        updateRootStatus();
    }

    private void updateRootStatus() {
        if (binding == null || repository == null) {
            return;
        }
        if (repository.isRootAuthorized()) {
            binding.txtRootStatus.setText(R.string.root_enabled);
            binding.txtRootStatus.setVisibility(View.VISIBLE);
        } else {
            binding.txtRootStatus.setVisibility(View.GONE);
        }
    }

    private void showProcInfo(ProcFileRepository.ProcFileEntry entry) {
        if (busy) {
            return;
        }
        if ("/proc/config.gz".equals(entry.path)) {
            runWithStoragePermission(() -> saveRawProcFile(entry));
            return;
        }
        setBusy(true);
        showLoadingDialog(getString(R.string.loading_read));
        executor.execute(() -> {
            try {
                ProcContentDocument document = repository.open(entry, getCacheDir());
                int lineCount = document.getAdapterCount();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        document.close();
                        return;
                    }
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    try {
                        showDetails(entry, document, lineCount);
                    } catch (RuntimeException e) {
                        document.close();
                        showShortMessage(getString(R.string.read_failed));
                    }
                });
            } catch (RootProcReader.RootRequiredException e) {
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    showShortMessage(getString(R.string.root_required_message));
                });
            } catch (IOException | RuntimeException e) {
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    showShortMessage(getString(R.string.read_failed));
                });
            }
        });
    }

    private void showDetails(ProcFileRepository.ProcFileEntry entry, ProcContentDocument document, int lineCount) {
        DialogProcInfoBinding dialogBinding = DialogProcInfoBinding.inflate(LayoutInflater.from(this));
        dialogBinding.txtProcInfoPath.setText(entry.path);
        dialogBinding.txtProcInfoStats.setText(getString(R.string.content_stats,
                document.getLineCount(), document.getByteCount()));
        ProcLineAdapter adapter = new ProcLineAdapter(this, document, lineCount);
        dialogBinding.listViewProcInfo.setAdapter(adapter);
        dialogBinding.listViewProcInfo.setDivider(null);
        dialogBinding.listViewProcInfo.setFastScrollEnabled(true);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(dialogBinding.getRoot())
                .create();
        DialogSession session = new DialogSession(entry, document, adapter, dialog, dialogBinding);
        currentDialogSession = session;

        dialogBinding.btnCopyProcInfo.setOnClickListener(view -> copyContent(session));
        dialogBinding.btnSaveProcInfo.setOnClickListener(view -> runWithStoragePermission(() -> saveText(session)));
        dialogBinding.btnScreenshotProcInfo.setOnClickListener(view -> runWithStoragePermission(() -> saveScreenshot(session)));
        dialogBinding.btnCloseDialog.setOnClickListener(view -> dialog.dismiss());
        dialog.setCancelable(false);
        dialog.setOnDismissListener(value -> {
            session.adapter.close();
            session.document.close();
            if (currentDialogSession == session) {
                currentDialogSession = null;
            }
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
    }

    private void copyContent(DialogSession session) {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null) {
            showShortMessage(getString(R.string.copy_failed));
            return;
        }
        try {
            String content = session.document.readAllText(MAX_CLIPBOARD_BYTES);
            clipboard.setPrimaryClip(ClipData.newPlainText(session.entry.path, content));
            showShortMessage(getString(R.string.copy_done));
        } catch (ProcContentDocument.ContentTooLargeException e) {
            showShortMessage(getString(R.string.copy_large_content));
        } catch (IOException | RuntimeException e) {
            showShortMessage(getString(R.string.copy_failed));
        }
    }

    private void saveText(DialogSession session) {
        setBusy(true);
        setDialogActionsEnabled(session, false);
        showLoadingDialog(getString(R.string.loading_save));
        executor.execute(() -> {
            try {
                String name = safeFileName(session.entry.path) + ".txt";
                publishFileToDownloads(session.document.getContentFile(), name, "text/plain");
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    setDialogActionsEnabled(session, true);
                    showShortMessage(getString(R.string.save_done, name));
                });
            } catch (IOException | RuntimeException e) {
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    setDialogActionsEnabled(session, true);
                    showShortMessage(getString(R.string.save_failed));
                });
            }
        });
    }

    private void setDialogActionsEnabled(DialogSession session, boolean enabled) {
        if (session.dialog.isShowing()) {
            session.dialogBinding.btnCopyProcInfo.setEnabled(enabled);
            session.dialogBinding.btnSaveProcInfo.setEnabled(enabled);
            session.dialogBinding.btnScreenshotProcInfo.setEnabled(enabled);
            session.dialogBinding.btnCloseDialog.setEnabled(enabled);
        }
    }

    private void saveScreenshot(DialogSession session) {
        View target = session.dialogBinding.listViewProcInfo;
        int sourceWidth = target.getWidth();
        int sourceHeight = target.getHeight();
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            showShortMessage(getString(R.string.screenshot_failed));
            return;
        }

        long pixels = (long) sourceWidth * sourceHeight;
        float scale = pixels > MAX_SCREENSHOT_PIXELS
                ? (float) Math.sqrt((double) MAX_SCREENSHOT_PIXELS / pixels)
                : 1f;
        int width = Math.max(1, Math.round(sourceWidth * scale));
        int height = Math.max(1, Math.round(sourceHeight * scale));
        Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.scale((float) width / sourceWidth, (float) height / sourceHeight);
            target.draw(canvas);
        } catch (RuntimeException | OutOfMemoryError e) {
            showShortMessage(getString(R.string.screenshot_failed));
            return;
        }

        String name = "procinfo_" + timestamp() + ".png";
        setBusy(true);
        setDialogActionsEnabled(session, false);
        showLoadingDialog(getString(R.string.loading_save));
        executor.execute(() -> {
            try {
                publishBitmapToPictures(name, "image/png", bitmap);
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    setDialogActionsEnabled(session, true);
                    showShortMessage(getString(R.string.screenshot_done, name));
                });
            } catch (IOException | RuntimeException e) {
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    setDialogActionsEnabled(session, true);
                    showShortMessage(getString(R.string.screenshot_failed));
                });
            } finally {
                if (!bitmap.isRecycled()) {
                    bitmap.recycle();
                }
            }
        });
    }

    private void saveRawProcFile(ProcFileRepository.ProcFileEntry entry) {
        setBusy(true);
        showLoadingDialog(getString(R.string.loading_save));
        executor.execute(() -> {
            File temporaryContent = null;
            try {
                temporaryContent = File.createTempFile("procinfo_raw_", ".gz", getCacheDir());
                repository.readToFile(entry, temporaryContent, true);
                String name = "config.gz";
                publishFileToDownloads(temporaryContent, name, "application/gzip");
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    showShortMessage(getString(R.string.save_done, name));
                });
            } catch (RootProcReader.RootRequiredException e) {
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    showShortMessage(getString(R.string.root_required_message));
                });
            } catch (IOException | RuntimeException e) {
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    showShortMessage(getString(R.string.save_failed));
                });
            } finally {
                if (temporaryContent != null) {
                    temporaryContent.delete();
                }
            }
        });
    }

    private void exportAllProcInfo() {
        if (busy || allEntries.isEmpty()) {
            return;
        }
        ArrayList<ProcFileRepository.ProcFileEntry> entries = new ArrayList<>(allEntries);
        setBusy(true);
        showLoadingDialog(getString(R.string.loading_export));
        executor.execute(() -> {
            File temporaryZip = null;
            int successCount = 0;
            int failedCount = 0;
            boolean allowRootRequest = true;
            ArrayList<String> failedPaths = new ArrayList<>();
            try {
                temporaryZip = File.createTempFile("procinfo_export_", ".zip", getCacheDir());
                try (OutputStream fileOutput = new BufferedOutputStream(new FileOutputStream(temporaryZip), BUFFER_SIZE);
                     ZipOutputStream zipOutput = new ZipOutputStream(fileOutput)) {
                    byte[] buffer = new byte[BUFFER_SIZE];
                    for (ProcFileRepository.ProcFileEntry entry : entries) {
                        File temporaryContent = File.createTempFile("procinfo_export_item_", ".tmp", getCacheDir());
                        boolean readable = false;
                        try {
                            repository.readToFile(entry, temporaryContent, allowRootRequest);
                            readable = true;
                        } catch (RootProcReader.RootRequiredException e) {
                            allowRootRequest = false;
                            failedCount++;
                            failedPaths.add(entry.path + " : " + getString(R.string.root_required_message));
                        } catch (IOException | RuntimeException e) {
                            failedCount++;
                            failedPaths.add(entry.path + " : " + getString(R.string.read_failed));
                        }

                        try {
                            if (readable) {
                                String archiveName = getArchiveEntryName(entry);
                                zipOutput.putNextEntry(new ZipEntry(archiveName));
                                long copied = 0L;
                                try (InputStream input = new FileInputStream(temporaryContent)) {
                                    int count;
                                    while ((count = input.read(buffer)) != -1) {
                                        zipOutput.write(buffer, 0, count);
                                        copied += count;
                                    }
                                }
                                zipOutput.closeEntry();
                                if (copied != temporaryContent.length()) {
                                    throw new IOException("Proc entry changed while exporting");
                                }
                                successCount++;
                            }
                        } finally {
                            temporaryContent.delete();
                        }
                    }

                    String report = buildExportReport(entries.size(), successCount, failedCount, failedPaths);
                    zipOutput.putNextEntry(new ZipEntry("EXPORT_REPORT.txt"));
                    zipOutput.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    zipOutput.closeEntry();
                }

                validateZipArchive(temporaryZip);
                String zipName = "proc_info_dump_" + timestamp() + ".zip";
                publishFileToDownloads(temporaryZip, zipName, "application/zip");
                int finalSuccessCount = successCount;
                int finalFailedCount = failedCount;
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    showShortMessage(getString(R.string.export_done, zipName, finalSuccessCount, finalFailedCount));
                });
            } catch (IOException | RuntimeException e) {
                postToUi(() -> {
                    setBusy(false);
                    dismissLoadingDialog();
                    updateRootStatus();
                    showShortMessage(getString(R.string.export_failed));
                });
            } finally {
                if (temporaryZip != null) {
                    temporaryZip.delete();
                }
            }
        });
    }

    private String getArchiveEntryName(ProcFileRepository.ProcFileEntry entry) {
        String name = entry.path.substring(1);
        if ("/proc/config.gz".equals(entry.path)) {
            return name;
        }
        return name + ".txt";
    }

    private String buildExportReport(int totalCount, int successCount, int failedCount, List<String> failedPaths) {
        StringBuilder report = new StringBuilder();
        report.append("ProcInfo export\n");
        report.append("Total entries: ").append(totalCount).append('\n');
        report.append("Saved entries: ").append(successCount).append('\n');
        report.append("Failed entries: ").append(failedCount).append('\n');
        report.append("Root access: ").append(repository.isRootAuthorized() ? "authorized" : "not authorized or not required").append('\n');
        if (!failedPaths.isEmpty()) {
            report.append("\nFailed paths\n");
            for (String failedPath : failedPaths) {
                report.append(failedPath).append('\n');
            }
        }
        return report.toString();
    }

    private void validateZipArchive(File archive) throws IOException {
        if (archive == null || !archive.isFile() || archive.length() < 22L) {
            throw new IOException("ZIP archive is incomplete");
        }
        int entryCount = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (ZipFile zipFile = new ZipFile(archive)) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                CRC32 crc = new CRC32();
                long byteCount = 0L;
                try (InputStream input = zipFile.getInputStream(entry)) {
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        crc.update(buffer, 0, count);
                        byteCount += count;
                    }
                }
                if (entry.getSize() != byteCount || entry.getCrc() != crc.getValue()) {
                    throw new IOException("ZIP entry verification failed: " + entry.getName());
                }
                entryCount++;
            }
        }
        if (entryCount == 0) {
            throw new IOException("ZIP archive contains no files");
        }
    }

    private void publishFileToDownloads(File source, String displayName, String mimeType) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ProcInfo/");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri == null) {
                throw new IOException("Unable to create download entry");
            }
            try (InputStream input = new BufferedInputStream(new FileInputStream(source), BUFFER_SIZE);
                 OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                if (output == null) {
                    throw new IOException("Unable to open download entry");
                }
                long copied = copy(input, output);
                if (copied != source.length()) {
                    throw new IOException("Saved file size mismatch");
                }
            } catch (IOException | RuntimeException e) {
                deleteMediaStoreEntry(uri);
                throw e;
            }
            markMediaStoreEntryPublished(uri);
            return;
        }

        File directory = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ProcInfo");
        ensureDirectory(directory);
        File target = new File(directory, displayName);
        try (InputStream input = new BufferedInputStream(new FileInputStream(source), BUFFER_SIZE);
             OutputStream output = new BufferedOutputStream(new FileOutputStream(target))) {
            long copied = copy(input, output);
            if (copied != source.length()) {
                throw new IOException("Saved file size mismatch");
            }
        } catch (IOException e) {
            target.delete();
            throw e;
        } catch (RuntimeException e) {
            target.delete();
            throw new IOException("Unable to save file", e);
        }
        scanMedia(target, mimeType);
    }

    private void publishBitmapToPictures(String displayName, String mimeType, Bitmap bitmap) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ProcInfo/");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri == null) {
                throw new IOException("Unable to create image entry");
            }
            try (OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                if (output == null || !bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw new IOException("Unable to encode screenshot");
                }
            } catch (IOException | RuntimeException e) {
                deleteMediaStoreEntry(uri);
                throw e;
            }
            markMediaStoreEntryPublished(uri);
            return;
        }

        File directory = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ProcInfo");
        ensureDirectory(directory);
        File file = new File(directory, displayName);
        try (OutputStream output = new BufferedOutputStream(new FileOutputStream(file))) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                throw new IOException("Unable to encode screenshot");
            }
        } catch (IOException e) {
            file.delete();
            throw e;
        }
        scanMedia(file, mimeType);
    }

    private void markMediaStoreEntryPublished(Uri uri) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        try {
            if (getContentResolver().update(uri, values, null, null) <= 0) {
                throw new IOException("Unable to publish saved file");
            }
        } catch (IOException e) {
            deleteMediaStoreEntry(uri);
            throw e;
        } catch (RuntimeException e) {
            deleteMediaStoreEntry(uri);
            throw new IOException("Unable to publish saved file", e);
        }
    }

    private void deleteMediaStoreEntry(Uri uri) {
        try {
            getContentResolver().delete(uri, null, null);
        } catch (RuntimeException ignored) {
        }
    }

    private void runWithStoragePermission(Runnable action) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingStorageAction = action;
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQUEST_STORAGE_PERMISSION);
            return;
        }
        action.run();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_STORAGE_PERMISSION) {
            return;
        }
        Runnable action = pendingStorageAction;
        pendingStorageAction = null;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (action != null) {
                action.run();
            }
        } else {
            showShortMessage(getString(R.string.storage_permission_denied));
        }
    }

    private void showLanguageDialog() {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        String current = preferences.getString(KEY_LANGUAGE, "system");
        String[] values = {"system", "ja", "en"};
        int selected = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(current)) {
                selected = i;
                break;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.language_title)
                .setSingleChoiceItems(R.array.language_options, selected, (dialog, which) -> {
                    preferences.edit().putString(KEY_LANGUAGE, values[which]).apply();
                    dialog.dismiss();
                    recreate();
                })
                .setNegativeButton(R.string.dialog_close, null)
                .show();
    }

    private void showLoadingDialog(String message) {
        dismissLoadingDialog();
        DialogLoadingBinding loadingBinding = DialogLoadingBinding.inflate(LayoutInflater.from(this));
        loadingBinding.txtLoadingMessage.setText(message);
        loadingDialog = new AlertDialog.Builder(this)
                .setView(loadingBinding.getRoot())
                .setCancelable(false)
                .create();
        loadingDialog.show();
    }

    private void dismissLoadingDialog() {
        if (loadingDialog != null) {
            if (loadingDialog.isShowing()) {
                loadingDialog.dismiss();
            }
            loadingDialog = null;
        }
    }

    private void setBusy(boolean value) {
        busy = value;
        if (binding != null) {
            binding.btnRefresh.setEnabled(!value);
            binding.btnExportAll.setEnabled(!value && !allEntries.isEmpty());
            binding.btnLanguage.setEnabled(!value);
        }
    }

    private void postToUi(Runnable action) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                action.run();
            }
        });
    }

    private void showShortMessage(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private String safeFileName(String path) {
        return path.substring(1).replace('/', '_').replace('\\', '_');
    }

    private String timestamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void ensureDirectory(File directory) throws IOException {
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Unable to create output directory");
        }
    }

    private void scanMedia(File file, String mimeType) {
        android.media.MediaScannerConnection.scanFile(this,
                new String[]{file.getAbsolutePath()},
                new String[]{mimeType},
                null);
    }

    private long copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long total = 0L;
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
            total += count;
        }
        output.flush();
        return total;
    }

    @Override
    protected void onDestroy() {
        dismissLoadingDialog();
        if (currentDialogSession != null && currentDialogSession.dialog.isShowing()) {
            currentDialogSession.dialog.dismiss();
        }
        executor.shutdownNow();
        binding = null;
        super.onDestroy();
    }

    private static final class DialogSession {
        final ProcFileRepository.ProcFileEntry entry;
        final ProcContentDocument document;
        final ProcLineAdapter adapter;
        final AlertDialog dialog;
        final DialogProcInfoBinding dialogBinding;

        DialogSession(ProcFileRepository.ProcFileEntry entry, ProcContentDocument document,
                      ProcLineAdapter adapter, AlertDialog dialog, DialogProcInfoBinding dialogBinding) {
            this.entry = entry;
            this.document = document;
            this.adapter = adapter;
            this.dialog = dialog;
            this.dialogBinding = dialogBinding;
        }
    }
}
