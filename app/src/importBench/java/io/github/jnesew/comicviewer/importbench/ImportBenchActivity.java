package io.github.jnesew.comicviewer.importbench;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.util.AtomicFile;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import io.github.jnesew.comicviewer.BuildConfig;
import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.model.SeriesGroup;
import io.github.jnesew.comicviewer.ui.HomeView;
import io.github.jnesew.comicviewer.util.Ui;

public final class ImportBenchActivity extends Activity implements HomeView.Listener {
    // Serialization also covers a previous Activity winding down after Back.
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private LinearLayout root;
    private ScrollView menu;
    private TextView status;
    private FrameLayout preview;
    private Button cancel;
    private Button export;
    private volatile boolean cancelled;
    private boolean running;
    private String[] suites;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(pad + insets.getSystemWindowInsetLeft(), pad + insets.getSystemWindowInsetTop(),
                    pad + insets.getSystemWindowInsetRight(), pad + insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        TextView title = Ui.text(this, getString(R.string.import_bench_name), 23, Ui.text(this));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        status = Ui.text(this, "", 15, Ui.accent(this));
        status.setPadding(0, pad / 2, 0, pad);
        root.addView(status);
        menu = new ScrollView(this);
        LinearLayout choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.VERTICAL);
        menu.addView(choices);
        choices.addView(Ui.text(this, getString(R.string.bench_intro), 15, Ui.textMuted(this)));
        suites = getResources().getStringArray(R.array.import_suites);
        for (int i = 0; i < suites.length; i++) {
            int suite = i;
            choices.addView(button(suites[i], v -> {
                if (suite == 7) confirmLimitRun();
                else start(suite);
            }));
        }
        choices.addView(Ui.text(this, getString(R.string.bench_warning), 14, Ui.textMuted(this)));
        export = button(getString(R.string.bench_export_runs), v -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_TITLE, "PComics-import-" + System.currentTimeMillis() + ".zip");
            startActivityForResult(intent, 1);
        });
        choices.addView(export);
        root.addView(menu, new LinearLayout.LayoutParams(-1, 0, 1));
        preview = new FrameLayout(this);
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        preview.setDescendantFocusability(FrameLayout.FOCUS_BLOCK_DESCENDANTS);
        root.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        cancel = button(getString(android.R.string.cancel), v -> {
            cancelled = true;
            cancel.setEnabled(false);
        });
        root.addView(cancel);
        setContentView(root);
        // The serialized worker cannot remove a fixture from an active run.
        WORKER.execute(() -> {
            limitFile().delete();
            try {
                ImportCase.clean(new File(getCacheDir(), "archive_sessions"));
            } catch (IOException error) {
                android.util.Log.w("ImportBench", "Could not remove stale session", error);
            }
        });
        idle("");
    }

    private Button button(String text, View.OnClickListener action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(text);
        button.setOnClickListener(action);
        return button;
    }

    void showGrid(View home) {
        preview.removeAllViews();
        if (home != null) {
            preview.addView(home);
            View shield = new View(this);
            shield.setClickable(true);
            preview.addView(shield);
        }
    }

    private File[] results() {
        File[] files = getFilesDir().listFiles((dir, name) -> name.startsWith("import-") && name.endsWith(".json"));
        return files == null ? new File[0] : files;
    }

    private void idle(String message) {
        if (isDestroyed()) return;
        running = false;
        int count = results().length;
        status.setText(getString(R.string.bench_saved, BuildConfig.BENCH_SOURCE, count, message));
        export.setEnabled(count > 0);
        menu.setVisibility(View.VISIBLE);
        cancel.setVisibility(View.GONE);
        preview.setVisibility(View.GONE);
        root.setKeepScreenOn(false);
    }

    private File limitFile() { return new File(getFilesDir(), Fixtures.LIMIT_BOOK); }

    private void confirmLimitRun() {
        boolean space = Fixtures.hasSpace(getFilesDir(), Fixtures.REQUIRED_FREE);
        android.app.AlertDialog.Builder dialog = new android.app.AlertDialog.Builder(this)
                .setTitle(suites[7])
                .setMessage(space ? R.string.bench_limit_warning : R.string.bench_limit_space)
                .setNegativeButton(android.R.string.cancel, null);
        if (space) dialog.setPositiveButton(android.R.string.ok, (d, w) -> start(7));
        dialog.show();
    }

    private void start(int suite) {
        if (running) return;
        running = true;
        cancelled = false;
        menu.setVisibility(View.GONE);
        preview.setVisibility(View.VISIBLE);
        cancel.setVisibility(View.VISIBLE);
        cancel.setEnabled(true);
        root.setKeepScreenOn(true);
        WORKER.execute(() -> run(suite));
    }

    private void run(int suite) {
        long started = System.currentTimeMillis();
        AtomicFile file = new AtomicFile(new File(getFilesDir(), "import-" + started + ".json"));
        String message;
        try {
            JSONArray cases = new JSONArray();
            if (suite == 7) java.nio.file.Files.deleteIfExists(limitFile().toPath());
            java.util.List<? extends ImportPlan.Scenario> plan = switch (suite) {
                case 5 -> OpeningPlan.cases();
                case 6, 7 -> OpeningPlan.comparison(suite == 7);
                default -> ImportPlan.cases(suite);
            };
            JSONObject run = new JSONObject().put("schema", 1).put("source", BuildConfig.BENCH_SOURCE)
                    .put("suite", suite).put("started", started).put("api", Build.VERSION.SDK_INT)
                    .put("power_save", getSystemService(PowerManager.class).isPowerSaveMode())
                    .put("charging", getSystemService(android.os.BatteryManager.class).isCharging())
                    .put("planned", plan.size()).put("cases", cases).put("status", "running");
            int failed = 0;
            for (var work : plan) {
                if (cancelled) break;
                int index = cases.length() + 1;
                String label = getString(R.string.bench_progress, index, plan.size(), work.id(),
                        work instanceof OpeningPlan opening ? opening.access().name() : work.coalesce() ? "B" : "A");
                runOnUiThread(() -> status.setText(label));
                save(file, run.put("current", index));
                try {
                    JSONObject result = work instanceof OpeningPlan opening ?
                            new OpeningCase(this, opening).run(() -> cancelled) :
                            new ImportCase(this, (ImportPlan.Work) work).run(() -> cancelled);
                    cases.put(result);
                    if (!result.getBoolean("valid")) failed++;
                } catch (Exception error) {
                    if (cancelled) break;
                    android.util.Log.e("ImportBench", "Case failed", error);
                    cases.put(new JSONObject().put("case", work.id()).put("valid", false)
                            .put("error", error.getClass().getSimpleName()));
                    failed++;
                    break;
                }
            }
            String state = cancelled ? "cancelled" : failed == 0 ? "passed" : "failed";
            save(file, run.put("status", state).put("failures", failed));
            message = getString(cancelled ? R.string.bench_cancelled : R.string.bench_finished, cases.length(), failed);
        } catch (Exception error) {
            android.util.Log.e("ImportBench", "Run failed", error);
            message = getString(R.string.bench_failed);
        } finally {
            if (suite == 7) limitFile().delete();
        }
        String finalMessage = message;
        runOnUiThread(() -> idle(finalMessage));
    }

    private static void save(AtomicFile file, JSONObject run) throws IOException {
        FileOutputStream out = file.startWrite();
        try {
            out.write(run.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (IOException error) {
            file.failWrite(out);
            throw error;
        }
    }

    @Override protected void onStop() {
        if (running) cancelled = true;
        super.onStop();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != 1 || result != RESULT_OK || data == null || data.getData() == null) return;
        menu.setVisibility(View.GONE);
        status.setText(R.string.bench_writing);
        WORKER.execute(() -> {
            try (var raw = getContentResolver().openOutputStream(data.getData(), "wt")) {
                if (raw == null) throw new IOException();
                try (ZipOutputStream zip = new ZipOutputStream(raw)) {
                    for (File file : results()) {
                        zip.putNextEntry(new ZipEntry(file.getName()));
                        Files.copy(file.toPath(), zip);
                        zip.closeEntry();
                    }
                }
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> idle(getString(R.string.bench_failed)));
                return;
            }
            runOnUiThread(() -> idle(getString(R.string.bench_written)));
        });
    }

    // The preview is read-only. Never launch a picker or mutate titles from a benchmark.
    @Override public void onOpenRequested() {}
    @Override public void onFavoriteRequested(ReadingProgress item) {}
    @Override public void onRecentRequested(ReadingProgress item) {}
    @Override public void onForgetRequested(ReadingProgress item) {}
    @Override public void onSeriesForgetRequested(SeriesGroup series) {}
    @Override public void onComicEditRequested(ReadingProgress item) {}
    @Override public void onComicReadStatusRequested(ReadingProgress item, boolean read) {}
    @Override public void onSeriesReadStatusRequested(SeriesGroup series, boolean read) {}
    @Override public void onSeriesFavoriteRequested(SeriesGroup series) {}
    @Override public void onFoldersRequested() {}
    @Override public void onAddFolderRequested() {}
    @Override public void onLibraryMenuRequested(View anchor) {}
}
