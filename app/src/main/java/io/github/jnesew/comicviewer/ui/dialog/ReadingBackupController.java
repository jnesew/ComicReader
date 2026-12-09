package io.github.jnesew.comicviewer.ui.dialog;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.provider.DocumentsContract;
import android.widget.Toast;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.data.ReadingStateBackupStore;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackupJson;

/** UI-owned manual backup workflow. Only temporary, user-selected SAF grants are used. */
public final class ReadingBackupController implements AutoCloseable {
    private static final int EXPORT_DOCUMENT = 4104;
    private static final int RESTORE_DOCUMENT = 4105;
    private static final String JSON = "application/json";

    private final Activity activity;
    private final ReadingStateBackupStore store;
    private final BooleanSupplier readerBusy;
    private final Runnable onLibraryChanged;
    private final Runnable importWithoutOpening;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            action -> new Thread(action, "reading-state-backup"));

    private AlertDialog dialog;
    private Job pending;
    private int pickerRequest;
    private ReadingStateBackupStore.Export preparedExport;
    private boolean closed;

    public ReadingBackupController(Activity activity, ReadingStateBackupStore store,
                                   BooleanSupplier readerBusy, Runnable onLibraryChanged,
                                   Runnable importWithoutOpening) {
        this.activity = activity;
        this.store = store;
        this.readerBusy = readerBusy;
        this.onLibraryChanged = onLibraryChanged;
        this.importWithoutOpening = importWithoutOpening;
    }

    /** Called on the main thread: a viewer must not save stale progress over a restore. */
    public boolean busy() {
        return pending != null || pickerRequest != 0 || dialog != null;
    }

    public void showOptions() {
        if (!canUse() || busy()) return;
        show(new AlertDialog.Builder(activity)
                .setTitle(R.string.reading_backup_title)
                .setItems(new CharSequence[]{
                        activity.getText(R.string.reading_backup_export),
                        activity.getText(R.string.reading_backup_restore),
                        activity.getText(R.string.reading_backup_add_comics)
                }, (window, choice) -> {
                    if (choice == 0) prepareExport();
                    else if (choice == 1) chooseDocument(RESTORE_DOCUMENT);
                    else importWithoutOpening.run();
                })
                .setNegativeButton(R.string.cancel, null));
    }

    private void prepareExport() {
        if (!canUse()) return;
        run(R.string.reading_backup_preparing, R.string.reading_backup_export_failed, true,
                store::snapshot, result -> {
                    var summary = new AlertDialog.Builder(activity)
                            .setTitle(R.string.reading_backup_export)
                            .setMessage(activity.getString(R.string.reading_backup_export_summary,
                                    result.backup().titles().size(), result.skippedTitles(),
                                    result.skippedImageFolders(), result.skippedSeries()));
                    if (result.backup().titles().isEmpty()) summary.setPositiveButton(R.string.ok, null);
                    else summary.setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.reading_backup_choose_location, (window, id) -> {
                                preparedExport = result;
                                chooseDocument(EXPORT_DOCUMENT);
                            });
                    show(summary);
                });
    }

    @SuppressWarnings("deprecation") // This Activity uses request codes for other SAF pickers.
    private void chooseDocument(int request) {
        if (!canUse()) {
            preparedExport = null;
            return;
        }
        Intent picker = new Intent(request == EXPORT_DOCUMENT
                ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType(JSON);
        picker.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        if (request == EXPORT_DOCUMENT) {
            picker.putExtra(Intent.EXTRA_TITLE, "PComics-reading-state.json");
            picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } else {
            picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        try {
            pickerRequest = request;
            activity.startActivityForResult(picker, request);
        } catch (RuntimeException unavailable) {
            pickerRequest = 0;
            preparedExport = null;
            message(R.string.reading_backup_picker_unavailable);
        }
    }

    /** The result is accepted only by the Activity instance that started the picker. */
    public boolean onDocumentResult(int request, int resultCode, Intent data) {
        if (request != EXPORT_DOCUMENT && request != RESTORE_DOCUMENT) return false;
        if (request != pickerRequest) {
            if (resultCode == Activity.RESULT_OK && canUse()) message(R.string.reading_backup_expired);
            return true;
        }
        pickerRequest = 0;
        var export = preparedExport;
        preparedExport = null;
        if (resultCode != Activity.RESULT_OK || !canUse()) return true;
        Uri uri = data == null ? null : data.getData();
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) ||
                !DocumentsContract.isDocumentUri(activity, uri)) {
            message(R.string.reading_backup_invalid_document);
            return true;
        }
        if (request == EXPORT_DOCUMENT && export != null) write(uri, export);
        else if (request == RESTORE_DOCUMENT) preview(uri);
        return true;
    }

    private void write(Uri uri, ReadingStateBackupStore.Export export) {
        run(R.string.reading_backup_writing, R.string.reading_backup_write_failed, false,
                cancellation -> {
                    store.writeExport(activity, uri, export, cancellation);
                    return export.backup().titles().size();
                }, count -> show(new AlertDialog.Builder(activity)
                        .setTitle(R.string.reading_backup_export)
                        .setMessage(activity.getString(R.string.reading_backup_export_complete, count))
                        .setPositiveButton(R.string.ok, null)));
    }

    private void preview(Uri uri) {
        run(R.string.reading_backup_checking, R.string.reading_backup_restore_failed, true,
                cancellation -> {
                    try (var descriptor = activity.getContentResolver()
                            .openAssetFileDescriptor(uri, "r", cancellation)) {
                        if (descriptor == null) throw new IOException("Cannot open backup file.");
                        try (InputStream input = descriptor.createInputStream()) {
                            var backup = ReadingStateBackupJson.read(new FilterInputStream(input) {
                                @Override public int read() throws IOException {
                                    cancellation.throwIfCanceled();
                                    return super.read();
                                }

                                @Override public int read(byte[] buffer, int offset, int length)
                                        throws IOException {
                                    cancellation.throwIfCanceled();
                                    return super.read(buffer, offset, length);
                                }
                            });
                            return store.preview(backup, cancellation);
                        }
                    }
                }, result -> {
                    var summary = new AlertDialog.Builder(activity)
                            .setTitle(R.string.reading_backup_restore)
                            .setMessage(activity.getString(R.string.reading_backup_restore_summary,
                                    result.matched(), result.unmatched(), result.ambiguous(),
                                    result.skippedPages()));
                    if (result.matched() == 0) summary.setPositiveButton(R.string.ok, null);
                    else summary.setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.reading_backup_merge, (window, id) -> restore(result));
                    show(summary);
                });
    }

    private void restore(ReadingStateBackupStore.Preview preview) {
        if (!canUse()) return;
        run(R.string.reading_backup_restoring, R.string.reading_backup_apply_failed, true,
                cancellation -> store.restore(preview, cancellation),
                result -> {
                    if (result.changed() > 0) onLibraryChanged.run();
                    show(new AlertDialog.Builder(activity)
                            .setTitle(R.string.reading_backup_restore)
                            .setMessage(activity.getString(R.string.reading_backup_restore_complete,
                                    result.matched(), result.changed(), result.positionsChanged()))
                            .setPositiveButton(R.string.ok, null));
                });
    }

    private <T> void run(int label, int errorMessage, boolean cancellable,
                         Worker<T> task, Consumer<T> resultHandler) {
        if (!canUse() || pending != null) return;
        Job job = new Job();
        pending = job;
        var builder = new AlertDialog.Builder(activity).setTitle(R.string.reading_backup_title)
                .setMessage(label).setCancelable(false);
        if (cancellable) builder.setNegativeButton(R.string.cancel, null);
        AlertDialog progress = show(builder);
        if (cancellable) progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            progress.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
            progress.setMessage(activity.getText(R.string.reading_backup_cancelling));
            job.cancellation.cancel();
        });
        worker.execute(() -> {
            try {
                T result = task.run(job.cancellation);
                main.post(() -> {
                    // A late cancellation on a read-only step must not open another dialog.
                    // A committed restore is reported as successful even if Cancel raced it.
                    if (finished(job) && canUse() && (!job.cancellation.isCanceled() ||
                            label == R.string.reading_backup_restoring)) resultHandler.accept(result);
                });
            } catch (OperationCanceledException ignored) {
                main.post(() -> finished(job));
            } catch (IOException | RuntimeException error) {
                int message = error instanceof ReadingStateBackupStore.LibraryChangedException
                        ? R.string.reading_backup_changed : errorMessage;
                main.post(() -> {
                    if (finished(job) && canUse()) message(message);
                });
            }
        });
    }

    private boolean finished(Job job) {
        if (closed || pending != job) return false;
        pending = null;
        dismiss();
        return true;
    }

    private boolean canUse() {
        return !closed && !activity.isFinishing() && !readerBusy.getAsBoolean();
    }

    private AlertDialog show(AlertDialog.Builder builder) {
        dismiss();
        AlertDialog next = builder.create();
        next.setOnDismissListener(window -> {
            if (dialog == next) dialog = null;
        });
        dialog = next;
        next.show();
        return next;
    }

    private void message(int message) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }

    private void dismiss() {
        AlertDialog old = dialog;
        dialog = null;
        if (old != null) old.dismiss();
    }

    @Override public void close() {
        closed = true;
        pickerRequest = 0;
        preparedExport = null;
        if (pending != null) pending.cancellation.cancel();
        pending = null;
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        dismiss();
    }

    public void awaitStopped() throws InterruptedException {
        worker.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
    }

    private static final class Job {
        final CancellationSignal cancellation = new CancellationSignal();
    }

    private interface Worker<T> {
        T run(CancellationSignal cancellation) throws IOException;
    }
}
