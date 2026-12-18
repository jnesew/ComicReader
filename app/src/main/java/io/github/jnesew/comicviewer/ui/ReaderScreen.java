package io.github.jnesew.comicviewer.ui;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.data.ReaderPreferences;
import io.github.jnesew.comicviewer.render.ComicCanvasView;
import io.github.jnesew.comicviewer.render.PagePreviewLoader;
import io.github.jnesew.comicviewer.ui.dialog.PageNavigator;
import io.github.jnesew.comicviewer.util.Ui;

import java.util.function.IntConsumer;

public final class ReaderScreen extends FrameLayout {
    public interface Listener {
        void onHome();
        void onPrevious();
        void onNext();
        void onVisualPageJump(int initialPage);
        void onBookmark();
        void onFavorite();
        default void onIssueDetails() { }
        void onRetryUnavailable();
        void onLayoutMenu(View anchor);
        void onFitMenu(View anchor);
        void onMoreMenu(View anchor);
        void onChromeVisibilityChanged(boolean visible);
    }

    private final ReaderPreferences preferences;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinearLayout topBar;
    private final LinearLayout bottomBar;
    private final TextView title;
    private final ImageButton bookmark;
    private final ImageButton favorite;
    private final ImageButton issueInfo;
    private boolean hasIssueDetails;
    private final TextView pageLabel;
    private final TextView zoomLabel;
    private final TextView modeLabel;
    private final PageSlider seekBar;
    private final LinearLayout navigationControls;
    private final TextView previousButton;
    private final TextView nextButton;
    private boolean rightToLeft;
    private final TextView retry;
    private boolean unavailable;
    private final LinearLayout status;
    private final LinearLayout pickerFooter;
    private final TextView selectionLabel;
    private PageNavigator navigator;
    private IntConsumer jump;
    private IntConsumer enterNumber;
    private int currentPage;
    private int currentEnd;
    private int insetTop;
    private int insetLeft;
    private int insetRight;
    private final Runnable hideChrome;
    private boolean chromeVisible = true;
    private int pageCount;

    public final ComicCanvasView canvas;

    public ReaderScreen(
            Context baseContext,
            ReaderPreferences preferences,
            Listener listener) {
        super(new android.view.ContextThemeWrapper(baseContext, R.style.Theme_ComicViewer));
        Context context = getContext();
        this.preferences = preferences;
        this.listener = listener;
        setBackgroundColor(Color.BLACK);

        canvas = new ComicCanvasView(context);
        addView(canvas, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        topBar = new LinearLayout(context);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(Ui.dp(context, 4), Ui.dp(context, 4), Ui.dp(context, 4), Ui.dp(context, 4));
        topBar.setBackgroundColor(Color.argb(224, 13, 16, 21));
        ImageButton home = Ui.iconButton(context, R.drawable.ic_back, context.getString(R.string.reader_back_to_library));
        home.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onHome();
        });
        topBar.addView(home);
        title = Ui.text(context, context.getString(R.string.reader_default_title), 16, Ui.text(getContext()));
        Ui.bold(title);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        topBar.addView(title, new LinearLayout.LayoutParams(0, Ui.dp(context, 52), 1f));
        bookmark = Ui.iconButton(context, R.drawable.ic_bookmark_outline, context.getString(R.string.reader_add_bookmark));
        bookmark.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onBookmark();
        });
        topBar.addView(bookmark);
        favorite = Ui.iconButton(context, R.drawable.ic_star_outline, context.getString(R.string.title_add_favorite));
        favorite.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onFavorite();
        });
        topBar.addView(favorite);
        issueInfo = Ui.iconButton(context, R.drawable.ic_info, context.getString(R.string.series_issue_details));
        issueInfo.setVisibility(GONE);
        issueInfo.setOnClickListener(view -> { keepChromeAwake(); listener.onIssueDetails(); });
        topBar.addView(issueInfo);
        ImageButton more = Ui.iconButton(context, R.drawable.ic_more, context.getString(R.string.reader_menu));
        more.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onMoreMenu(view);
        });
        topBar.addView(more);
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        addView(topBar, topParams);

        bottomBar = new LinearLayout(context);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setPadding(Ui.dp(context, 10), Ui.dp(context, 8), Ui.dp(context, 10), Ui.dp(context, 8));
        bottomBar.setBackgroundColor(Color.argb(232, 13, 16, 21));

        status = new LinearLayout(context);
        status.setGravity(Gravity.CENTER_VERTICAL);
        pageLabel = Ui.text(context, context.getString(R.string.reader_page_label, 1, 1), 13, Ui.text(getContext()));
        pageLabel.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onVisualPageJump(canvas.page());
        });
        pageLabel.setFocusable(true);
        pageLabel.setTooltipText(context.getString(R.string.reader_jump_to_page));
        setPageLabel(pageLabel.getText());
        status.addView(pageLabel, new LinearLayout.LayoutParams(0, Ui.dp(context, 48), 1f));
        retry = Ui.text(context, context.getString(R.string.reader_retry), 14, Ui.accent(getContext()));
        retry.setPadding(Ui.dp(context, 8), 0, Ui.dp(context, 8), 0);
        retry.setMinHeight(Ui.dp(context, 48));
        retry.setClickable(true);
        retry.setFocusable(true);
        retry.setVisibility(GONE);
        retry.setOnClickListener(view -> listener.onRetryUnavailable());
        status.addView(retry);
        zoomLabel = Ui.text(context, context.getString(R.string.reader_fit_width), 13, Ui.accent(getContext()));
        zoomLabel.setGravity(Gravity.CENTER);
        zoomLabel.setPadding(Ui.dp(context, 12), 0, Ui.dp(context, 8), 0);
        zoomLabel.setBackground(Ui.rounded(Ui.surfaceHigh(context), Ui.dp(context, 18), 0, 0));
        zoomLabel.setCompoundDrawablesRelative(null, null,
                Ui.icon(context, R.drawable.ic_chevron_down, 18, Ui.accent(context)), null);
        zoomLabel.setClickable(true);
        zoomLabel.setFocusable(true);
        zoomLabel.setContentDescription(context.getString(R.string.reader_page_fit_zoom_menu));
        zoomLabel.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onFitMenu(view);
        });
        status.addView(zoomLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(context, 48)));
        bottomBar.addView(status);

        seekBar = new PageSlider(context);
        seekBar.setMax(0);
        seekBar.setContentDescription(context.getString(R.string.reader_page_slider));
        bottomBar.addView(seekBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 48)));

        LinearLayout controls = new LinearLayout(context);
        navigationControls = controls;
        controls.setGravity(Gravity.CENTER);
        TextView previous = Ui.iconButton(context, "‹", context.getString(R.string.reader_previous_page));
        previousButton = previous;
        previous.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onPrevious();
        });
        controls.addView(previous, new LinearLayout.LayoutParams(0, Ui.dp(context, 52), 1f));
        modeLabel = Ui.text(context, context.getString(R.string.reader_layout_single), 12, Ui.text(getContext()));
        modeLabel.setGravity(Gravity.CENTER);
        modeLabel.setClickable(true);
        modeLabel.setFocusable(true);
        modeLabel.setBackground(Ui.rounded(Ui.surfaceHigh(getContext()), Ui.dp(context, 18), 0, 0));
        modeLabel.setContentDescription(context.getString(R.string.reader_choose_layout));
        modeLabel.setMaxLines(2);
        modeLabel.setPadding(Ui.dp(context, 12), 0, Ui.dp(context, 6), 0);
        modeLabel.setCompoundDrawablesRelative(null, null,
                Ui.icon(context, R.drawable.ic_chevron_down, 18, Ui.text(context)), null);
        modeLabel.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onLayoutMenu(view);
        });
        LinearLayout.LayoutParams modeParams = new LinearLayout.LayoutParams(
                Ui.dp(context, 148), Ui.dp(context, 48));
        modeParams.leftMargin = Ui.dp(context, 8);
        modeParams.rightMargin = Ui.dp(context, 8);
        controls.addView(modeLabel, modeParams);
        TextView next = Ui.iconButton(context, "›", context.getString(R.string.reader_next_page));
        nextButton = next;
        next.setOnClickListener(view -> {
            keepChromeAwake();
            listener.onNext();
        });
        controls.addView(next, new LinearLayout.LayoutParams(0, Ui.dp(context, 52), 1f));
        bottomBar.addView(controls);

        pickerFooter = new LinearLayout(context);
        pickerFooter.setGravity(Gravity.CENTER_VERTICAL);
        pickerFooter.setVisibility(GONE);
        selectionLabel = Ui.text(context, "", 13, Ui.text(context));
        pickerFooter.addView(selectionLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView typeNumber = Ui.text(context, context.getString(R.string.reader_jump_enter_number), 14, Ui.accent(context));
        typeNumber.setGravity(Gravity.CENTER);
        typeNumber.setMaxLines(2);
        typeNumber.setFocusable(true);
        typeNumber.setOnClickListener(v -> finishNavigation(enterNumber));
        pickerFooter.addView(typeNumber, new LinearLayout.LayoutParams(0, Ui.dp(context, 52), 1.15f));
        bottomBar.addView(pickerFooter);


        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        addView(bottomBar, bottomParams);

        bottomBar.setOnClickListener(v -> dismissPageNavigation());
        bottomBar.setFocusable(false);
        bottomBar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        setOnApplyWindowInsetsListener((view, insets) -> {
            insetTop = insets.getSystemWindowInsetTop();
            insetLeft = insets.getSystemWindowInsetLeft();
            insetRight = insets.getSystemWindowInsetRight();
            topBar.setPadding(Ui.dp(context, 4) + insetLeft, Ui.dp(context, 4) + insetTop,
                    Ui.dp(context, 4) + insetRight, Ui.dp(context, 4));
            bottomBar.setPadding(Ui.dp(context, 10) + insetLeft, Ui.dp(context, 8),
                    Ui.dp(context, 10) + insetRight, Ui.dp(context, 8) + insets.getSystemWindowInsetBottom());
            if (navigator != null) positionNavigator();
            return insets;
        });
        hideChrome = this::hideChromeNow;
    }

    public void setTitle(String value) {
        title.setText(value);
    }

    private void setPageLabel(CharSequence text) {
        pageLabel.setText(text);
        pageLabel.setContentDescription(unavailable ? null
                : getResources().getString(R.string.reader_page_jump_open, text));
    }

    public void updatePosition(int page, int pageEnd, int count) {
        if (unavailable) {
            setPageLabel(getResources().getText(R.string.comic_status_unavailable));
            return;
        }
        pageCount = Math.max(1, count);
        currentPage = page;
        currentEnd = pageEnd;
        if (navigator != null) return;
        setPageLabel(pageEnd > page
                ? getResources().getString(
                        R.string.reader_page_range_label, page + 1, pageEnd + 1, pageCount)
                : getResources().getString(R.string.reader_page_label, page + 1, pageCount));
        seekBar.setMax(Math.max(0, pageCount - 1));
        seekBar.setProgress(Math.max(0, Math.min(page, pageCount - 1)));
    }

    public void updateZoom(String mode, float zoom, boolean gesturesLocked) {
        String zoomText = switch (mode) {
            case ComicCanvasView.FIT_PAGE -> getResources().getString(R.string.reader_fit_page);
            case ComicCanvasView.MANUAL -> getResources().getString(
                    R.string.reader_width_percent, Math.round(zoom * 100f));
            case ComicCanvasView.CONTINUOUS ->
                    zoom == 1f ? getResources().getString(R.string.reader_fit_width) :
                            getResources().getString(
                                    R.string.reader_width_percent, Math.round(zoom * 100f));
            default -> getResources().getString(R.string.reader_fit_width);
        };
        zoomLabel.setText(gesturesLocked
                ? getResources().getString(R.string.reader_zoom_locked_label, zoomText)
                : zoomText);
        zoomLabel.setContentDescription(getResources().getString(gesturesLocked
                ? R.string.reader_zoom_locked_description
                : R.string.reader_page_fit_zoom_menu));
    }

    public void updateMode(String readingMode) {
        modeLabel.setText(layoutLabel(readingMode));
    }

    public static int layoutLabel(String readingMode) {
        return switch (readingMode) {
            case ComicCanvasView.CONTINUOUS -> R.string.reader_layout_continuous;
            case ComicCanvasView.SPREAD -> R.string.reader_layout_spread;
            default -> R.string.reader_layout_single;
        };
    }

    public void updateBookmark(boolean bookmarked) {
        bookmark.setImageResource(bookmarked ? R.drawable.ic_bookmark_filled : R.drawable.ic_bookmark_outline);
        bookmark.setSelected(bookmarked);
        bookmark.setImageTintList(android.content.res.ColorStateList.valueOf(bookmarked ? Ui.accent(getContext()) : Ui.text(getContext())));
        bookmark.setContentDescription(getResources().getString(bookmarked ?
                R.string.reader_remove_bookmark : R.string.reader_add_bookmark));
    }

    public void updateFavorite(boolean favorited) {
        favorite.setImageResource(favorited ? R.drawable.ic_star_filled : R.drawable.ic_star_outline);
        favorite.setSelected(favorited);
        favorite.setImageTintList(android.content.res.ColorStateList.valueOf(favorited ? Ui.accent(getContext()) : Ui.text(getContext())));
        favorite.setContentDescription(getResources().getString(favorited
                ? R.string.title_remove_favorite_named : R.string.title_add_favorite_named, title.getText()));
    }

    public void setIssueDetailsAvailable(boolean available) {
        hasIssueDetails = available;
        requestLayout();
    }

    public boolean isIssueInfoVisible() { return issueInfo.getVisibility() == VISIBLE; }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        float scale = Math.max(1f, getResources().getConfiguration().fontScale);
        issueInfo.setVisibility(hasIssueDetails && MeasureSpec.getSize(widthSpec) - insetLeft - insetRight >= Ui.dp(getContext(), 360 * scale)
                ? VISIBLE : GONE);
        super.onMeasure(widthSpec, heightSpec);
    }

    public void setUnavailable(boolean value) {
        unavailable = value;
        bookmark.setEnabled(!value);
        bookmark.setAlpha(value ? 0.35f : 1f);
        seekBar.setEnabled(!value);
        seekBar.setAlpha(value ? 0.35f : 1f);
        retry.setVisibility(value ? VISIBLE : GONE);
        pageLabel.setEnabled(!value);
        pageLabel.setClickable(!value);
        pageLabel.setFocusable(!value);
        pageLabel.setTooltipText(value ? null : getResources().getText(R.string.reader_jump_to_page));
        if (value) {
            dismissPageNavigation();
            setPageLabel(getResources().getText(R.string.comic_status_unavailable));
        }
    }

    public boolean isRightToLeft() { return rightToLeft; }

    public void setRightToLeft(boolean value) {
        rightToLeft = value;
        canvas.setRightToLeft(value);
        int direction = value ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR;
        seekBar.setLayoutDirection(direction);
        navigationControls.setLayoutDirection(direction);
        previousButton.setText(value ? "›" : "‹");
        nextButton.setText(value ? "‹" : "›");
    }

    public boolean navigating() { return navigator != null; }

    public void showPageNavigation(int page, int count, PagePreviewLoader previews,
            IntConsumer onJump, IntConsumer onEnterNumber) {
        if (unavailable || navigator != null || count < 1) return;
        if (!chromeVisible) showChrome();
        handler.removeCallbacks(hideChrome);
        jump = onJump;
        enterNumber = onEnterNumber;
        navigator = new PageNavigator(getContext(), getWidth() - insetLeft - insetRight,
                page, count, rightToLeft, !seekBar.directDrag(), previews,
                this::selectPage, () -> finishNavigation(jump),
                this::dismissPageNavigation);
        canvas.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        topBar.setVisibility(INVISIBLE);
        status.setVisibility(INVISIBLE);
        navigationControls.setVisibility(GONE);
        pickerFooter.setVisibility(VISIBLE);
        addView(navigator);
        positionNavigator();
        selectPage(page);
    }

    private void positionNavigator() {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        // The footer replaces the navigation buttons at the same height, keeping the track fixed.
        params.bottomMargin = seekBar.getLayoutParams().height + previousButton.getLayoutParams().height + bottomBar.getPaddingBottom();
        navigator.setPadding(insetLeft + Ui.dp(getContext(), 8), insetTop + Ui.dp(getContext(), 6),
                insetRight + Ui.dp(getContext(), 8), Ui.dp(getContext(), 6));
        navigator.setLayoutParams(params);
    }

    private void selectPage(int page) {
        if (navigator == null) return;
        navigator.select(page);
        seekBar.setProgress(navigator.selected());
        selectionLabel.setText(getResources().getString(R.string.reader_page_label, navigator.selected() + 1, pageCount));
    }

    private void finishNavigation(IntConsumer action) {
        if (navigator == null) return;
        int target = navigator.selected();
        dismissPageNavigation();
        action.accept(target);
    }

    public boolean dismissPageNavigation() {
        if (navigator == null) return false;
        navigator.close();
        removeView(navigator);
        navigator = null;
        jump = null;
        enterNumber = null;
        canvas.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        topBar.setVisibility(chromeVisible ? VISIBLE : INVISIBLE);
        status.setVisibility(VISIBLE);
        navigationControls.setVisibility(VISIBLE);
        pickerFooter.setVisibility(GONE);
        updatePosition(currentPage, currentEnd, pageCount);
        keepChromeAwake();
        return true;
    }

    /** Keep the original SeekBar as the touch target even when its preview is expanded. */
    private final class PageSlider extends SeekBar implements SeekBar.OnSeekBarChangeListener {
        private final int slop;
        private float startX;
        private boolean dragging;
        private boolean cancelled;
        private boolean tracking;
        private boolean startedInPicker;
        private int initialPage;

        PageSlider(Context context) {
            super(context);
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
            setOnSeekBarChangeListener(this);
            setOnClickListener(v -> {
                if (navigating()) finishNavigation(jump);
                else listener.onVisualPageJump(getProgress());
            });
        }

        boolean directDrag() {
            return tracking && dragging && !startedInPicker;
        }

        @Override public boolean performClick() {
            if (!isEnabled()) return false;
            return super.performClick();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                startX = event.getX();
                dragging = false;
                cancelled = false;
            } else if (action == MotionEvent.ACTION_CANCEL) {
                cancelled = true;
            } else if (!dragging && Math.abs(event.getX() - startX) > slop) {
                dragging = true;
                if (directDrag()) listener.onVisualPageJump(getProgress());
            }
            boolean handled = super.onTouchEvent(event);
            if (handled && isEnabled() && action == MotionEvent.ACTION_UP && !dragging && !startedInPicker) {
                performClick();
            }
            return handled;
        }

        @Override public void onStartTrackingTouch(SeekBar bar) {
            tracking = true;
            startedInPicker = navigating();
            initialPage = getProgress();
            handler.removeCallbacks(hideChrome);
        }

        @Override public void onProgressChanged(SeekBar bar, int page, boolean fromUser) {
            if (!fromUser || unavailable) return;
            if (navigating()) selectPage(page);
            else if (!tracking) listener.onVisualPageJump(page);
        }

        @Override public void onStopTrackingTouch(SeekBar bar) {
            tracking = false;
            if (!navigating()) {
                if (cancelled || dragging || startedInPicker) setProgress(currentPage);
                keepChromeAwake();
            } else if (cancelled) {
                if (startedInPicker) selectPage(initialPage);
                else dismissPageNavigation();
            } else if (!startedInPicker && dragging) {
                finishNavigation(jump);
            }
        }
    }

    public void toggleChrome() {
        if (chromeVisible) hideChrome.run();
        else showChrome();
    }

    public void showChrome() {
        handler.removeCallbacks(hideChrome);
        chromeVisible = true;
        topBar.setVisibility(VISIBLE);
        bottomBar.setVisibility(VISIBLE);
        topBar.animate().cancel();
        bottomBar.animate().cancel();
        topBar.setAlpha(0f);
        bottomBar.setAlpha(0f);
        topBar.setTranslationY(-Ui.dp(getContext(), 16));
        bottomBar.setTranslationY(Ui.dp(getContext(), 16));
        topBar.animate().alpha(1f).translationY(0f).setDuration(160).start();
        bottomBar.animate().alpha(1f).translationY(0f).setDuration(160).start();
        listener.onChromeVisibilityChanged(true);
        keepChromeAwake();
    }

    public void keepChromeAwake() {
        handler.removeCallbacks(hideChrome);
        if (chromeVisible && !navigating() && preferences.autoHideControls()) {
            handler.postDelayed(hideChrome, 3500L);
        }
    }

    private void hideChromeNow() {
        if (!chromeVisible || navigating()) return;
        chromeVisible = false;
        topBar.animate().cancel();
        bottomBar.animate().cancel();
        topBar.animate().alpha(0f).translationY(-topBar.getHeight() * 0.25f)
                .setDuration(170).withEndAction(() -> topBar.setVisibility(INVISIBLE)).start();
        bottomBar.animate().alpha(0f).translationY(bottomBar.getHeight() * 0.25f)
                .setDuration(170).withEndAction(() -> bottomBar.setVisibility(INVISIBLE)).start();
        listener.onChromeVisibilityChanged(false);
    }
}
