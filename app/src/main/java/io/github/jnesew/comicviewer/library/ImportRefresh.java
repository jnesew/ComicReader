package io.github.jnesew.comicviewer.library;

import android.os.Handler;

/** Main-thread library refreshes shared by manual imports and watched folders. */
public final class ImportRefresh implements AutoCloseable {
    private static final long WINDOW_MS = 250;
    private final Handler main;
    private final Runnable refresh;
    private boolean started;
    private boolean closed;
    private Runnable pending;

    public ImportRefresh(Handler main, Runnable refresh) {
        this.main = main;
        this.refresh = refresh;
    }

    public void itemImported() {
        if (closed || pending != null) return;
        if (!started) {
            started = true;
            refresh.run();
            return;
        }
        // Later items share the same deadline, even during a sustained import.
        pending = new Runnable() {
            @Override public void run() {
                if (pending != this) return;
                pending = null;
                refresh.run();
            }
        };
        main.postDelayed(pending, WINDOW_MS);
    }

    /** The final callback can include reconciliation changes with no preceding item. */
    public void refreshNow() {
        if (closed) return;
        cancelPending();
        started = false;
        refresh.run();
    }

    private void cancelPending() {
        if (pending != null) main.removeCallbacks(pending);
        pending = null;
    }

    @Override public void close() {
        closed = true;
        cancelPending();
    }
}
