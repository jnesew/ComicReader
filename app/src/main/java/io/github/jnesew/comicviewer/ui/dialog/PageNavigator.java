package io.github.jnesew.comicviewer.ui.dialog;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.render.PagePreviewLoader;
import io.github.jnesew.comicviewer.util.Ui;

import java.util.function.IntConsumer;

/** Temporary page selection above the reader's live slider. Borrows the current document's loader. */
@android.annotation.SuppressLint("ViewConstructor") // Created only for the current reader session.
public final class PageNavigator extends LinearLayout {
    private static final long PREVIEW_SETTLE_MS = 60;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Context context;
    private final PagePreviewLoader loader;
    private final PageJumpSelection selection;
    private final IntConsumer onSelect;
    private final Runnable open;
    private final Card[] cards;
    private final LinearLayout focus;
    private final FrameLayout stage;
    private final ImageView preview;
    private final TextView message;
    private final Runnable load = this::requestPreviews;
    private long epoch;
    private int firstVisible = -1;
    private boolean closed;

    public PageNavigator(Context context, int width, int page, int count,
            boolean rightToLeft, boolean showOpenHint, PagePreviewLoader loader,
            IntConsumer onSelect, Runnable open, Runnable cancel) {
        super(context);
        this.context = context;
        this.loader = loader;
        this.onSelect = onSelect;
        this.open = open;
        selection = new PageJumpSelection(count, page, (width - dp(16)) / dp(54));
        setGravity(Gravity.CENTER);
        setBackgroundColor(Color.argb(214, 0, 0, 0));
        setOnClickListener(v -> cancel.run());
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setAccessibilityPaneTitle(context.getString(R.string.reader_jump_to_page));
        }

        focus = new LinearLayout(context);
        focus.setOrientation(VERTICAL);
        focus.setGravity(Gravity.CENTER);
        addView(focus, new LayoutParams(MATCH, 0, 1));
        stage = new FrameLayout(context);
        focus.addView(stage, new LayoutParams(MATCH, 0, 1));
        message = Ui.text(context, "", 13, Color.WHITE);
        message.setGravity(Gravity.CENTER);
        message.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        stage.addView(message, new FrameLayout.LayoutParams(MATCH, MATCH));
        preview = new ImageView(context);
        preview.setFocusable(true);
        preview.setOnClickListener(v -> open.run());
        stage.addView(preview, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
        if (showOpenHint) {
            TextView hint = Ui.text(context, context.getString(R.string.reader_preview_open), 13, Color.WHITE);
            hint.setGravity(Gravity.CENTER);
            hint.setOnClickListener(v -> open.run());
            hint.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            hint.setFocusable(false);
            focus.addView(hint, new LayoutParams(WRAP, dp(32)));
        }

        LinearLayout strip = new LinearLayout(context);
        strip.setGravity(Gravity.CENTER);
        strip.setLayoutDirection(rightToLeft ? LAYOUT_DIRECTION_RTL : LAYOUT_DIRECTION_LTR);
        cards = new Card[selection.visibleCount];
        for (int slot = 0; slot < cards.length; slot++) {
            Card card = new Card(slot);
            cards[slot] = card;
            LayoutParams params = new LayoutParams(WRAP, WRAP);
            params.setMarginStart(dp(3));
            params.setMarginEnd(dp(3));
            strip.addView(card.view, params);
        }
        addView(strip, new LayoutParams(WRAP, WRAP));
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) {
                Bitmap large = loader.cached(selected(), true);
                showImage(large != null ? large : selectedCard().bitmap);
            }
        });
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        int height = MeasureSpec.getSize(heightSpec) - getPaddingTop() - getPaddingBottom();
        boolean compact = height < dp(226) && width >= dp(360);
        setOrientation(compact ? HORIZONTAL : VERTICAL);
        focus.getLayoutParams().width = compact ? 0 : MATCH;
        focus.getLayoutParams().height = compact ? MATCH : 0;
        int available = compact ? Math.min(width - dp(100), Math.max(width / 2, cards.length * dp(54))) : width;
        int cellWidth = Math.max(1, Math.min(dp(82), available / cards.length - dp(6)));
        int cellHeight = Math.max(dp(36), Math.min(dp(92), Math.min(cellWidth * 3 / 2,
                compact ? height - dp(30) : height / 4)));
        for (Card card : cards) {
            card.view.getLayoutParams().width = cellWidth;
            card.frame.getLayoutParams().height = cellHeight;
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    public int selected() { return selection.selected(); }

    public void select(int page) {
        if (closed) return;
        selection.select(page);
        invalidateRequests();
        boolean moved = firstVisible != selection.firstVisible();
        firstVisible = selection.firstVisible();
        for (int slot = 0; slot < cards.length; slot++) {
            int target = firstVisible + slot;
            Card card = cards[slot];
            if (moved || card.view.isSelected() != (target == selected())) {
                card.bind(target);
                card.setSelected(target == selected());
            }
            if (moved || card.bitmap == null) card.showPreview(loader.cached(target, false));
        }
        preview.setContentDescription(context.getString(R.string.reader_open_page, selected() + 1));
        message.setText("");
        Bitmap large = loader.cached(selected(), true);
        showImage(large != null ? large : selectedCard().bitmap);
        if (large == null && selectedCard().bitmap == null) {
            // Keep the latest target visible while the thumb is moving.
            long requestEpoch = epoch;
            loader.request(selected(), false, new PagePreviewLoader.Callback() {
                @Override public void onPreviewReady(int index, Bitmap bitmap) {
                    if (closed || epoch != requestEpoch || index != selected()) return;
                    selectedCard().showPreview(bitmap);
                    showImage(bitmap);
                }
                @Override public void onPreviewUnavailable(int index) { /* Enlarged request follows. */ }
            });
        }
        postDelayed(load, PREVIEW_SETTLE_MS);
    }

    private Card selectedCard() { return cards[selected() - firstVisible]; }

    private void showImage(Bitmap bitmap) {
        preview.setImageBitmap(bitmap);
        preview.setVisibility(bitmap == null ? INVISIBLE : VISIBLE);
        if (bitmap == null || stage.getHeight() == 0 || stage.getWidth() == 0) return;
        // Show the beginning of very tall strips instead of a thin, full-length sliver.
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        int visibleHeight = h > 3 * w ? 2 * w : h;
        float scale = Math.min((float) stage.getWidth() / w, (float) stage.getHeight() / visibleHeight);
        Matrix matrix = new Matrix();
        matrix.setScale(scale, scale);
        preview.setScaleType(ImageView.ScaleType.MATRIX);
        preview.setImageMatrix(matrix);
        preview.setLayoutParams(new FrameLayout.LayoutParams(Math.max(1, Math.round(w * scale)),
                Math.max(1, Math.round(visibleHeight * scale)), Gravity.CENTER));
    }

    public void close() {
        closed = true;
        invalidateRequests();
        preview.setImageDrawable(null);
        for (Card card : cards) card.showPreview(null);
    }

    private void invalidateRequests() {
        epoch++;
        removeCallbacks(load);
        loader.cancel();
    }

    private void requestPreviews() {
        requestNext(selection.previewOrder(), 0, epoch);
    }

    private void requestNext(int[] order, int index, long requestEpoch) {
        if (closed || epoch != requestEpoch) return;
        int next = index;
        while (next < order.length && next > 0 && cards[order[next] - firstVisible].bitmap != null) next++;
        if (next == order.length) return;
        int page = order[next];
        int remaining = next + 1;
        loader.request(page, page == selected(), new PagePreviewLoader.Callback() {
            @Override public void onPreviewReady(int readyPage, Bitmap bitmap) { complete(readyPage, bitmap); }
            @Override public void onPreviewUnavailable(int failedPage) { complete(failedPage, null); }

            private void complete(int resolvedPage, Bitmap bitmap) {
                if (closed || epoch != requestEpoch || resolvedPage != page) return;
                Card card = cards[page - firstVisible];
                if (page == selected()) {
                    if (bitmap != null) {
                        showImage(bitmap);
                        card.showPreview(loader.cached(page, false));
                    } else if (card.bitmap == null) {
                        message.setText(R.string.reader_preview_unavailable);
                    }
                } else {
                    card.showPreview(bitmap);
                }
                requestNext(order, remaining, requestEpoch);
            }
        });
    }

    private int dp(float value) { return Ui.dp(context, value); }

    private final class Card {
        final LinearLayout view = new LinearLayout(context);
        final FrameLayout frame = new FrameLayout(context);
        final ImageView image = new ImageView(context);
        final TextView placeholder = Ui.text(context, "–", 16, Ui.textMuted(context));
        final TextView numeral = Ui.text(context, "", 13, Ui.text(context));
        final TextView check = Ui.text(context, "✓", 13, Ui.surface(context));
        Bitmap bitmap;

        Card(int slot) {
            view.setOrientation(LinearLayout.VERTICAL);
            view.setFocusable(true);
            view.setMinimumHeight(dp(48));
            view.setOnClickListener(v -> {
                int target = firstVisible + slot;
                if (target == selected()) open.run();
                else onSelect.accept(target);
            });

            frame.setPadding(dp(3), dp(3), dp(3), dp(3));
            view.addView(frame, new LinearLayout.LayoutParams(MATCH, WRAP));
            placeholder.setGravity(Gravity.CENTER);
            frame.addView(placeholder, new FrameLayout.LayoutParams(MATCH, MATCH));
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            frame.addView(image, new FrameLayout.LayoutParams(MATCH, MATCH));
            check.setGravity(Gravity.CENTER);
            check.setBackground(Ui.rounded(Ui.accent(context), dp(12), 0, 0));
            FrameLayout.LayoutParams badge = new FrameLayout.LayoutParams(
                    dp(23), dp(23), Gravity.TOP | Gravity.END);
            frame.addView(check, badge);
            frame.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);

            numeral.setGravity(Gravity.CENTER);
            numeral.setSingleLine(true);
            numeral.setEllipsize(android.text.TextUtils.TruncateAt.END);
            numeral.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            view.addView(numeral, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        void bind(int page) {
            numeral.setText(String.format(context.getResources().getConfiguration().getLocales().get(0),
                    "%d", page + 1));
            view.setContentDescription(page == selected() ? context.getString(R.string.reader_open_page, page + 1)
                    : context.getString(R.string.reader_page_label, page + 1, selection.pageCount));
        }

        void setSelected(boolean selected) {
            view.setSelected(selected);
            frame.setBackground(Ui.rounded(Ui.surfaceHigh(context), dp(8),
                    Ui.accent(context), selected ? dp(2) : 0));
            check.setVisibility(selected ? View.VISIBLE : View.GONE);
            numeral.setTextColor(selected ? Ui.accent(context) : Ui.text(context));
        }

        void showPreview(Bitmap bitmap) {
            this.bitmap = bitmap;
            image.setImageBitmap(bitmap);
            placeholder.setVisibility(bitmap == null ? View.VISIBLE : View.INVISIBLE);
        }
    }
}
