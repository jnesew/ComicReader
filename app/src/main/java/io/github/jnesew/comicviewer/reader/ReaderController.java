package io.github.jnesew.comicviewer.reader;
import android.app.Activity;
import android.net.Uri;
import android.view.KeyEvent;
import android.view.View;
import android.widget.PopupMenu;
import android.widget.Toast;
import io.github.jnesew.comicviewer.data.ReaderPreferences;
import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.model.ReadingDirection;
import io.github.jnesew.comicviewer.model.ReaderDefaults;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.render.ComicCanvasView;
import io.github.jnesew.comicviewer.render.PagePreviewLoader;
import io.github.jnesew.comicviewer.ui.dialog.ReaderOptionsDialog;
import io.github.jnesew.comicviewer.ui.dialog.ComicDetailsDialog;
import io.github.jnesew.comicviewer.ui.dialog.ReaderNavigationDialogs;
import io.github.jnesew.comicviewer.ui.dialog.VisualPageJumpDialog;
import io.github.jnesew.comicviewer.ui.ReaderScreen;
import io.github.jnesew.comicviewer.util.SeriesNavigator;
import java.util.List;
import android.content.Context;
import io.github.jnesew.comicviewer.R;

/** Reader UI commands, separate from document ownership and Android Activity lifecycle. */
public final class ReaderController implements ReaderScreen.Listener, ComicCanvasView.Listener {
    public interface Host {
        void onHome();
        void onComicEditRequested(ReadingProgress progress);
        void onChromeVisibilityChanged(boolean visible);
        void onKeepScreenOnChanged();
    }
    private final ReaderSession session;
    private final Context context;
    private final Host host;
    public ReaderController(ReaderSession session, Host host) {
        this.session = session;
        this.context = session.context;
        this.host = host;
    }
    @Override public void onHome() { host.onHome(); }
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (session.readerActive && session.document() != null && session.preferences.volumeNavigation() &&
                (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN || event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                navigateVolume(event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1);
            }
            return true;
        }
        if (session.readerActive && session.document() != null && event.getAction() == KeyEvent.ACTION_DOWN &&
                event.getRepeatCount() == 0) {
            if (session.preferences.matches("next", event) || session.preferences.matches("next_alt", event)) {
                navigate(1);
                return true;
            }
            if (session.preferences.matches("previous", event) || session.preferences.matches("previous_alt", event)) {
                navigate(-1);
                return true;
            }
            if (event.getMetaState() == 0) {
                switch (event.getKeyCode()) {
                    case KeyEvent.KEYCODE_MOVE_HOME -> {
                        session.reader.canvas.showPage(0, 0f);
                        return true;
                    }
                    case KeyEvent.KEYCODE_MOVE_END -> {
                        session.reader.canvas.showPage(session.document().count() - 1, 0f);
                        return true;
                    }
                    case KeyEvent.KEYCODE_B -> {
                        onBookmark();
                        return true;
                    }
                    case KeyEvent.KEYCODE_W -> {
                        session.reader.canvas.fitWidth();
                        return true;
                    }
                    case KeyEvent.KEYCODE_F -> {
                        session.reader.canvas.fitPage();
                        return true;
                    }
                    case KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> {
                        session.reader.canvas.multiplyZoom(1.15f);
                        return true;
                    }
                    case KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                        session.reader.canvas.multiplyZoom(1f / 1.15f);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Override
    public void onPrevious() {
        navigate(-1);
    }

    @Override
    public void onNext() {
        navigate(1);
    }

    @Override
    public void onSeek(int targetPage) {
        if (session.document() == null || session.document().isUnavailable()) return;
        session.reader.canvas.showPage(clamp(targetPage, 0, session.document().count() - 1), 0f);
        session.reader.keepChromeAwake();
    }

    @Override
    public void onPagePreviewRequested(int page) {
        if (session.pagePreviewLoader != null) session.pagePreviewLoader.request(page);
    }

    @Override
    public void onPagePreviewCancelled() {
        if (session.pagePreviewLoader != null) session.pagePreviewLoader.cancel();
    }

    @Override
    public void onBookmark() {
        if (session.document() == null || session.document().isUnavailable()) return;
        boolean added = session.database.toggleBookmark(session.document().key(), session.reader.canvas.page());
        session.reader.updateBookmark(added);
        Toast.makeText(context,
                added ? context.getString(R.string.reader_bookmarked_page, session.reader.canvas.page() + 1)
                        : context.getString(R.string.reader_removed_bookmark),
                Toast.LENGTH_SHORT).show();
    }

    @Override public void onIssueDetails() {
        var dialog = createIssueDetails();
        if (dialog != null) dialog.show();
    }

    android.app.AlertDialog createIssueDetails() {
        if (session.document() == null || session.progress() == null) return null;
        var metadata = session.document().isUnavailable()
                ? session.database.publicationMetadata(session.document().key()) : session.document().metadata();
        return new ComicDetailsDialog().create(context, session.progress(), metadata);
    }

    @Override
    public void onLayoutMenu(View anchor) {
        PopupMenu menu = new PopupMenu(context, anchor);
        menu.getMenu().add(0, 4, 0, R.string.reader_use_global_default)
                .setCheckable(true)
                .setChecked(session.progress() != null && !session.progress().readingModeOverride)
                .setOnMenuItemClickListener(item -> {
                    changeReadingLayout(session.preferences.defaultReadingLayout(), false);
                    return true;
                });
        addLayoutChoice(menu, 1, R.string.reader_layout_single, ComicCanvasView.SINGLE);
        addLayoutChoice(menu, 2, R.string.reader_layout_spread, ComicCanvasView.SPREAD);
        addLayoutChoice(menu, 3, R.string.reader_layout_continuous, ComicCanvasView.CONTINUOUS);
        menu.getMenu().setGroupCheckable(0, true, true);
        ComicDocument selected = session.document();
        if (selected != null && !selected.isUnavailable() && !selected.supportsRenderedTiles() &&
                ComicCanvasView.SINGLE.equals(session.reader.canvas.readingMode())) {
            menu.getMenu().add(1, 5, 5, R.string.reader_split_wide_pages)
                    .setCheckable(true)
                    .setChecked(session.preferences.splitWidePages(selected.key()))
                    .setOnMenuItemClickListener(item -> {
                        if (session.document() == selected &&
                                ComicCanvasView.SINGLE.equals(session.reader.canvas.readingMode())) {
                            boolean enabled = !session.preferences.splitWidePages(selected.key());
                            session.preferences.setSplitWidePages(selected.key(), enabled);
                            session.reader.canvas.setSplitWidePages(enabled);
                            session.reader.keepChromeAwake();
                        }
                        return true;
                    });
        }
        menu.show();
    }

    private void addLayoutChoice(
            PopupMenu menu, int itemId, int label, String readingMode) {
        menu.getMenu().add(0, itemId, itemId, label)
                .setCheckable(true)
                .setChecked(session.progress() != null && session.progress().readingModeOverride &&
                        readingMode.equals(session.reader.canvas.readingMode()))
                .setOnMenuItemClickListener(item -> {
                    changeReadingLayout(readingMode, true);
                    return true;
                });
    }

    private void changeReadingLayout(String readingMode, boolean overridden) {
        if (session.document() == null || session.progress() == null) return;
        String mode = ReaderDefaults.normalizeLayout(readingMode);
        session.progress().readingModeOverride = overridden;
        session.progress().readingMode = mode;
        session.database.setReadingMode(session.document().key(), mode, overridden);
        if (!ComicCanvasView.CONTINUOUS.equals(mode) && session.reader.canvas.isContinuous()) {
            session.continuous.leaveContinuousSession(mode);
        } else {
            session.reader.canvas.setReadingMode(mode);
            if (ComicCanvasView.CONTINUOUS.equals(mode)) session.continuous.beginContinuousSession();
        }
        session.reader.updateMode(session.reader.canvas.readingMode());
        session.saves.scheduleSave();
        session.reader.keepChromeAwake();
    }

    @Override
    public void onFitMenu(View anchor) {
        PopupMenu menu = new PopupMenu(context, anchor);
        menu.getMenu().add(R.string.reader_fit_width).setOnMenuItemClickListener(item -> {
            session.reader.canvas.fitWidth();
            return true;
        });
        menu.getMenu().add(R.string.reader_fit_page).setEnabled(!session.reader.canvas.isContinuous())
                .setOnMenuItemClickListener(item -> {
                    session.reader.canvas.fitPage();
                    return true;
                });
        menu.getMenu().add(R.string.reader_actual_size).setOnMenuItemClickListener(item -> {
            session.reader.canvas.actualSize();
            return true;
        });
        menu.getMenu().add(R.string.reader_zoom_in).setOnMenuItemClickListener(item -> {
            session.reader.canvas.multiplyZoom(1.2f);
            return true;
        });
        menu.getMenu().add(R.string.reader_zoom_out).setOnMenuItemClickListener(item -> {
            session.reader.canvas.multiplyZoom(1f / 1.2f);
            return true;
        });
        boolean gesturesLocked = session.reader.canvas.zoomGesturesLocked();
        menu.getMenu().add(gesturesLocked
                ? R.string.reader_unlock_zoom_gestures
                : R.string.reader_lock_zoom_gestures).setOnMenuItemClickListener(item -> {
                    boolean locked = !session.reader.canvas.zoomGesturesLocked();
                    session.reader.canvas.setZoomGesturesLocked(locked);
                    if (session.progress() != null) session.progress().zoomGesturesLocked = locked;
                    session.reader.updateZoom(
                            session.reader.canvas.zoomMode(), session.reader.canvas.zoom(), locked);
                    session.saves.scheduleSave();
                    return true;
                });
        menu.show();
    }

    @Override
    public void onMoreMenu(View anchor) {
        PopupMenu menu = new PopupMenu(context, anchor);
        menu.getMenu().add(R.string.reader_jump_to_page)
                .setEnabled(session.document() != null && !session.document().isUnavailable()).setOnMenuItemClickListener(item -> {
            showJumpDialog();
            return true;
        });
        if (!session.reader.isIssueInfoVisible()) {
            menu.getMenu().add(R.string.series_issue_details).setEnabled(session.document() != null)
                    .setOnMenuItemClickListener(item -> { onIssueDetails(); return true; });
        }
        menu.getMenu().add(R.string.reader_bookmarks)
                .setEnabled(session.document() != null && !session.document().isUnavailable()).setOnMenuItemClickListener(item -> {
            showBookmarks();
            return true;
        });
        if (session.progress() != null) {
            if (session.document() != null && !session.document().isUnavailable()) {
                menu.getMenu().add(session.progress().isCompleted()
                        ? R.string.comic_mark_unread : R.string.comic_mark_read)
                        .setOnMenuItemClickListener(item -> {
                            setActiveReadStatus(!session.progress().isCompleted());
                            return true;
                        });
            }
            menu.getMenu().add(R.string.comic_edit)
                    .setOnMenuItemClickListener(item -> {
                        host.onComicEditRequested(session.progress());
                        return true;
                    });
            menu.getMenu().add(R.string.reader_reading_direction).setOnMenuItemClickListener(item -> {
                showReadingDirection();
                return true;
            });
        }
        menu.getMenu().add(R.string.reader_options).setOnMenuItemClickListener(item -> {
            showReaderOptions();
            return true;
        });
        menu.show();
    }

    @Override
    public void onChromeVisibilityChanged(boolean visible) {
        if (session.readerActive) host.onChromeVisibilityChanged(visible);
    }

    @Override
    public void onReaderPositionChanged(String documentKey, int page, float pageRatio) {
        if (session.document() == null || session.progress() == null) return;
        if (session.reader.canvas.isContinuous() && !documentKey.isEmpty() &&
                !documentKey.equals(session.document().key())) {
            if (!session.continuous.switchContinuousIssue(documentKey)) return;
        }
        session.progress().page = session.reader.canvas.pageEnd();
        session.progress().scrollRatio = pageRatio;
        session.reader.updatePosition(page, session.reader.canvas.pageEnd(), session.document().count());
        session.reader.updateBookmark(session.database.isBookmarked(session.document().key(), page));
        session.saves.scheduleSave();
    }

    @Override
    public void onReaderZoomChanged(String mode, float zoom) {
        if (session.progress() == null) return;
        session.progress().zoomMode = mode;
        session.progress().zoom = zoom;
        session.reader.updateZoom(mode, zoom, session.reader.canvas.zoomGesturesLocked());
        session.saves.scheduleSave();
    }

    @Override
    public void onNavigateRequested(int delta) {
        navigate(delta);
    }

    @Override
    public void onChromeToggleRequested() {
        session.reader.toggleChrome();
    }

    @Override
    public void onContinuousBoundaryApproached(int direction) {
        session.continuous.requestContinuousAdjacent(direction, false);
    }

    @Override
    public void onContinuousBoundaryRetry(int direction) {
        session.continuous.requestContinuousAdjacent(direction, true);
    }

    @Override
    public void onContinuousReadingCompleted(String documentKey) {
        markReadIfAvailable(documentKey);
    }

    @Override
    public void onContinuousIssueCrossedByScroll(String previousKey, String nextKey) {
        if (!previousKey.equals(nextKey)) markReadIfAvailable(previousKey);
    }

    @Override
    public void onRetryUnavailable() {
        if (session.document() != null && session.document().isUnavailable()) onUnavailableRetry(session.document().key());
    }

    @Override
    public void onUnavailableRetry(String key) {
        if (session.comicOpening) return;
        session.openComic(Uri.parse(key), false, ReaderSession.OpenPosition.BEGINNING, session.reader.canvas.readingMode());
    }

    private void navigateVolume(int direction) {
        if (session.document() == null || session.comicOpening) return;
        if (!session.reader.canvas.isContinuous()) {
            navigate(direction);
            return;
        }
        if (session.reader.canvas.scrollContinuousViewport(direction)) return;
        boolean boundary = direction > 0 ? session.reader.canvas.isAtDocumentEnd()
                : session.reader.canvas.isAtDocumentStart();
        if (boundary && direction > 0) markReadIfAvailable(session.document().key());
        if (boundary && openAdjacentSeriesIssue(direction)) return;
        Toast.makeText(context, direction > 0 ? R.string.reader_last_page : R.string.reader_first_page,
                Toast.LENGTH_SHORT).show();
    }

    private void navigate(int delta) {
        if (session.document() == null || session.comicOpening) return;
        if (session.reader.canvas.isContinuous()) {
            session.saves.saveNow();
            String previousKey = session.document().key();
            if (session.reader.canvas.moveContinuousPage(delta)) {
                if (delta > 0 && !previousKey.equals(session.document().key())) {
                    markReadIfAvailable(previousKey);
                }
                return;
            }
        }
        var canvas = session.reader.canvas;
        int target = canvas.navigationTarget(delta);
        if (canvas.isContinuous() ? target == canvas.page() : !canvas.canMovePaged(delta)) {
            if (delta > 0 && session.reader.canvas.isAtDocumentEnd()) {
                markReadIfAvailable(session.document().key());
            }
            if (delta > 0 && session.reader.canvas.isAtDocumentEnd() && openAdjacentSeriesIssue(1)) return;
            if (delta < 0 && session.reader.canvas.isAtDocumentStart() && openAdjacentSeriesIssue(-1)) return;
            Toast.makeText(context,
                    delta < 0 ? R.string.reader_first_page : R.string.reader_last_page,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        session.saves.saveNow();
        if (canvas.isContinuous()) canvas.showPage(target, 0f);
        else canvas.movePaged(delta);
    }

    private void setActiveReadStatus(boolean read) {
        if (session.document() == null || session.document().isUnavailable() ||
                session.progress() == null) return;
        if (session.database.setReadStatus(session.document().key(), read)) {
            session.progress().read = read;
            session.progress().readStatusChangedAt = System.currentTimeMillis();
        }
    }

    private void markReadIfAvailable(String key) {
        if (key == null || key.isEmpty()) return;
        ReadingProgress progress = session.progress();
        if (progress != null && key.equals(progress.uri)) {
            if (!progress.read) setActiveReadStatus(true);
            return;
        }
        ReadingProgress previous = session.database.get(key);
        if (!previous.uri.isEmpty() && previous.available && !previous.read &&
                session.database.setReadStatus(key, true)) {
            DocumentResources retained = session.continuous.continuousResources.get(key);
            if (retained != null) retained.progress.read = true;
        }
    }

    private boolean openAdjacentSeriesIssue(int direction) {
        if (session.progress() == null || session.progress().seriesId <= 0L) return false;
        List<ReadingProgress> issues = session.database.seriesIssues(session.progress().seriesId);
        if (issues.size() <= 1) return false;
        ReadingProgress adjacent = direction > 0
                ? SeriesNavigator.nextIssue(issues, session.progress().uri)
                : SeriesNavigator.previousIssue(issues, session.progress().uri);
        if (adjacent == null) {
            Toast.makeText(context, direction > 0
                            ? R.string.reader_end_of_series : R.string.reader_start_of_series,
                    Toast.LENGTH_SHORT).show();
            return true;
        }
        if (!adjacent.available) {
            if (session.reader.canvas.isContinuous()) {
                session.continuous.requestContinuousAdjacent(direction, false);
            } else {
                session.continuous.cancelContinuousPrefetch();
                ++session.openGeneration;
                session.activateUnavailable(adjacent, session.reader.canvas.readingMode());
            }
            return true;
        }
        if (session.reader.canvas.isContinuous()) {
            session.continuous.requestContinuousAdjacent(direction, false);
            return true;
        }
        session.saves.saveNow();
        String readingMode = session.reader.canvas.readingMode();
        ReaderSession.OpenPosition position = direction > 0 ? ReaderSession.OpenPosition.BEGINNING : ReaderSession.OpenPosition.END;
        session.openComic(Uri.parse(adjacent.uri), false, position, readingMode);
        return true;
    }

    @Override public void onVisualPageJump() {
        ComicDocument selected = session.document();
        PagePreviewLoader previews = session.pagePreviewLoader;
        if (!canJump(selected, previews)) return;
        session.dismissPageNavigation();
        session.reader.dismissPagePreview();
        VisualPageJumpDialog dialog = new VisualPageJumpDialog(session.reader.getContext(),
                session.reader.canvas.page(), selected.count(), session.reader.isRightToLeft(),
                previews, () -> canJump(selected, previews),
                page -> {
                    if (canJump(selected, previews)) onSeek(page);
                },
                page -> showJumpDialog(selected, previews, page),
                dismissed -> {
                    if (session.visualPageJump == dismissed) session.visualPageJump = null;
                });
        session.visualPageJump = dialog;
        dialog.show();
    }

    private boolean canJump(ComicDocument document, PagePreviewLoader previews) {
        return session.readerActive && !session.destroyed && document != null
                && !document.isUnavailable() && document.count() > 0
                && session.document() == document && previews != null
                && session.pagePreviewLoader == previews;
    }

    private void showJumpDialog() {
        showJumpDialog(session.document(), session.pagePreviewLoader, session.reader.canvas.page());
    }

    private void showJumpDialog(ComicDocument selected, PagePreviewLoader previews, int initialPage) {
        if (!canJump(selected, previews)) return;
        session.dismissPageNavigation();
        var dialog = new ReaderNavigationDialogs(context).showJump(initialPage, selected.count(),
                page -> {
                    if (canJump(selected, previews)) session.reader.canvas.showPage(page, 0f);
                });
        session.numericPageJump = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (session.numericPageJump == dialog) session.numericPageJump = null;
        });
    }

    private void showBookmarks() {
        if (session.document() == null || session.document().isUnavailable()) return;
        ComicDocument selected = session.document();
        new ReaderNavigationDialogs(context).showBookmarks(session.database.bookmarks(session.document().key()), page -> {
            if (session.document() == selected) session.reader.canvas.showPage(page, 0f);
        });
    }

    @Override public void onFavorite() {
        if (session.document() == null || session.progress() == null) return;
        session.progress().favorite = session.database.toggleFavorite(session.document().key());
        session.reader.updateFavorite(session.progress().favorite);
        Toast.makeText(context, context.getString(
                session.progress().favorite ? R.string.title_added_favorite : R.string.title_removed_favorite,
                session.progress().title), Toast.LENGTH_SHORT).show();
    }

    private ReaderOptionsDialog optionsDialog() {
        return new ReaderOptionsDialog(context, session.preferences, new ReaderOptionsDialog.Listener() {
            @Override public void onOptionsSaved(ReaderOptionsDialog.Options options) {
                session.preferences.setTapZones(options.tapZones());
                session.preferences.setVolumeNavigation(options.volumeNavigation());
                session.preferences.setRememberZoom(options.rememberZoom());
                session.preferences.setDefaultZoomMode(options.defaultZoom());
                session.preferences.setDefaultReadingLayout(options.defaultLayout());
                session.preferences.setDefaultReadingDirection(options.defaultDirection());
                session.setBufferingLevel(options.bufferingLevel());
                if (session.readerActive && session.progress() != null && session.document() != null) {
                    if (!session.progress().readingModeOverride) {
                        changeReadingLayout(options.defaultLayout(), false);
                    }
                    if (!session.progress().readingDirectionOverride) {
                        applyReadingDirection();
                    }
                }
                session.preferences.setKeepScreenOn(options.keepScreenOn());
                session.preferences.setAutoHideControls(options.autoHideControls());
                session.reader.canvas.setTapZones(options.tapZones());
                host.onKeepScreenOnChanged();
                if (!options.autoHideControls() && session.readerActive) session.reader.showChrome();
            }
            @Override public void onThemeSelected(String key, int color) {
                session.preferences.setCanvasTheme(key);
                session.reader.canvas.setCanvasColor(color);
            }
            @Override public void onShortcutSelected(String action, ReaderPreferences.Shortcut shortcut) {
                session.preferences.setShortcut(action, shortcut);
            }
            @Override public void onShortcutsReset() { session.preferences.resetShortcuts(); }
        });
    }

    public void showReaderOptions() { optionsDialog().show(); }

    private void showReadingDirection() {
        if (session.document() == null || session.progress() == null) return;
        ComicDocument selected = session.document();
        optionsDialog().showReadingDirection(session.progress().readingDirectionOverride
                ? session.progress().readingDirection : null, direction -> {
            if (session.document() == selected) setReadingDirection(direction);
        });
    }

    private void setReadingDirection(String direction) {
        if (session.document() == null || session.progress() == null) return;
        boolean overridden = direction != null;
        String normalized = overridden ? ReadingDirection.normalize(direction)
                : session.preferences.defaultReadingDirection();
        session.progress().readingDirection = normalized;
        session.progress().readingDirectionOverride = overridden;
        session.database.setReadingDirection(session.document().key(), normalized, overridden);
        applyReadingDirection();
    }

    private void applyReadingDirection() {
        if (session.document() == null || session.progress() == null) return;
        session.reader.setRightToLeft(ReadingDirection.isRightToLeft(
                ReaderDefaults.direction(session.progress().readingDirection,
                        session.progress().readingDirectionOverride,
                        session.preferences.defaultReadingDirection()),
                session.document().suggestedRightToLeft()));
        session.reader.keepChromeAwake();
    }
    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
