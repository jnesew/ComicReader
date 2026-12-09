package io.github.jnesew.comicviewer.ui.dialog;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.render.PagePreviewLoader;
import io.github.jnesew.comicviewer.util.Ui;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** A transient choice of physical page; borrows, but never owns, the active preview loader. */
public final class VisualPageJumpDialog {
    private static final long PREVIEW_SETTLE_MS = 50;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context context;
    private final Dialog dialog;
    private final LinearLayout body;
    private final TextView position;
    private final SeekBar slider;
    private final Card[] cards;
    private final int width;
    private final PageJumpSelection selection;
    private final PagePreviewLoader loader;
    private final BooleanSupplier isCurrentDocument;
    private final Consumer<VisualPageJumpDialog> onDismissed;
    private final Runnable load = this::requestPreviews;
    private int firstVisible = -1;
    private long epoch;
    private boolean closed;

    public VisualPageJumpDialog(Context context, int page, int count, boolean rightToLeft,
            PagePreviewLoader loader, BooleanSupplier isCurrentDocument,
            IntConsumer onJump, IntConsumer onEnterNumber,
            Consumer<VisualPageJumpDialog> onDismissed) {
        this.context = context;
        this.loader = loader;
        this.isCurrentDocument = isCurrentDocument;
        this.onDismissed = onDismissed;
        width = Math.min(context.getResources().getDisplayMetrics().widthPixels, dp(620));
        int slots = (width - dp(24)) / dp(54);
        selection = new PageJumpSelection(count, page, slots);

        dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setTitle(R.string.reader_jump_to_page);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnDismissListener(ignored -> finish());

        body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(12), dp(12), dp(12), dp(8));
        body.setBackground(Ui.rounded(Ui.surface(context), dp(20), 0, 0));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            body.setAccessibilityPaneTitle(context.getString(R.string.reader_jump_to_page));
        }

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(context, context.getString(R.string.reader_jump_to_page),
                18, Ui.text(context));
        Ui.bold(title);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
        Button enterPage = button(R.string.reader_jump_enter_number);
        enterPage.setOnClickListener(v -> finishWith(onEnterNumber));
        // Limit the label to its side so a large font can wrap rather than hiding the heading.
        enterPage.setMaxWidth(Math.max(dp(80), (width - dp(24)) / 2));
        header.addView(enterPage, new LinearLayout.LayoutParams(WRAP, WRAP));
        body.addView(header, new LinearLayout.LayoutParams(MATCH, WRAP));

        int direction = rightToLeft ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR;
        LinearLayout strip = new LinearLayout(context);
        strip.setGravity(Gravity.CENTER);
        strip.setLayoutDirection(direction);
        cards = new Card[selection.visibleCount];
        int cellWidth = Math.min(dp(110), (width - dp(24)) / selection.visibleCount - dp(6));
        for (int slot = 0; slot < cards.length; slot++) {
            Card card = new Card(slot);
            cards[slot] = card;
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    Math.max(dp(48), cellWidth), WRAP);
            params.setMarginStart(dp(3));
            params.setMarginEnd(dp(3));
            strip.addView(card.view, params);
        }
        body.addView(strip, new LinearLayout.LayoutParams(MATCH, WRAP));

        slider = new SeekBar(context);
        slider.setMax(count - 1);
        slider.setEnabled(count > 1);
        slider.setContentDescription(context.getString(R.string.reader_page_slider));
        slider.setLayoutDirection(direction);
        slider.setProgress(selection.selected());
        body.addView(slider, new LinearLayout.LayoutParams(MATCH, dp(48)));

        position = Ui.text(context, "", 13, Ui.textMuted(context));
        position.setGravity(Gravity.CENTER);
        body.addView(position, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout actions = new LinearLayout(context);
        actions.setGravity(Gravity.END);
        Button cancel = button(R.string.cancel);
        cancel.setOnClickListener(v -> dismiss());
        actions.addView(cancel, new LinearLayout.LayoutParams(WRAP, WRAP));
        Button go = button(R.string.go);
        go.setOnClickListener(v -> finishWith(onJump));
        actions.addView(go, new LinearLayout.LayoutParams(WRAP, WRAP));
        body.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));

        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser) select(value);
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });

        ScrollView scroll = new ScrollView(context);
        scroll.addView(body, new ScrollView.LayoutParams(MATCH, WRAP));
        dialog.setContentView(scroll);
    }

    public void show() {
        if (closed) return;
        if (!isCurrentDocument.getAsBoolean()) {
            finish();
            return;
        }
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.52f);
        window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dialog.show();
        window.setLayout(width, WRAP);
        showSelection();
    }

    public void dismiss() {
        finish();
        dialog.dismiss();
    }

    private void finishWith(IntConsumer action) {
        if (!canUse()) return;
        int target = selection.selected();
        dismiss();
        action.accept(target);
    }

    private void finish() {
        if (closed) return;
        closed = true;
        invalidateRequests();
        for (Card card : cards) card.image.setImageDrawable(null);
        onDismissed.accept(this);
    }

    private boolean canUse() {
        return !closed && dialog.isShowing() && isCurrentDocument.getAsBoolean();
    }

    private void select(int page) {
        if (!canUse() || selection.selected() == page) return;
        selection.select(page);
        slider.setProgress(selection.selected());
        showSelection();
    }

    private void showSelection() {
        invalidateRequests();
        int first = selection.firstVisible();
        boolean moved = first != firstVisible;
        firstVisible = first;
        for (int slot = 0; slot < cards.length; slot++) {
            Card card = cards[slot];
            int page = first + slot;
            if (moved) card.bind(page);
            card.setSelected(page == selection.selected());
        }
        position.setText(context.getString(R.string.reader_page_label,
                selection.selected() + 1, selection.pageCount));
        body.postDelayed(load, PREVIEW_SETTLE_MS);
    }

    private void invalidateRequests() {
        epoch++;
        body.removeCallbacks(load);
        if (isCurrentDocument.getAsBoolean()) loader.cancel();
    }

    private void requestPreviews() {
        requestNext(selection.previewOrder(), 0, epoch);
    }

    private void requestNext(int[] order, int index, long requestEpoch) {
        if (!canUse() || epoch != requestEpoch) return;
        int next = index;
        while (next < order.length && cards[order[next] - firstVisible].resolved) next++;
        if (next == order.length) return;
        int page = order[next];
        int remaining = next + 1;
        loader.request(page, new PagePreviewLoader.Callback() {
            @Override public void onPreviewReady(int readyPage, Bitmap bitmap) {
                complete(readyPage, bitmap);
            }

            @Override public void onPreviewUnavailable(int failedPage) {
                complete(failedPage, null);
            }

            private void complete(int resolvedPage, Bitmap bitmap) {
                if (!canUse() || epoch != requestEpoch || resolvedPage != page) return;
                Card card = cards[page - firstVisible];
                card.showPreview(bitmap);
                requestNext(order, remaining, requestEpoch);
            }
        });
    }

    private Button button(int label) {
        Button button = new Button(context, null, android.R.attr.borderlessButtonStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(ColorStateList.valueOf(Ui.accent(context)));
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        return button;
    }

    private int dp(float value) { return Ui.dp(context, value); }

    private final class Card {
        final LinearLayout view = new LinearLayout(context);
        final FrameLayout frame = new FrameLayout(context);
        final ImageView image = new ImageView(context);
        final TextView placeholder = Ui.text(context, "–", 16, Ui.textMuted(context));
        final TextView numeral = Ui.text(context, "", 13, Ui.text(context));
        final TextView check = Ui.text(context, "✓", 13, Ui.surface(context));
        boolean resolved;

        Card(int slot) {
            view.setOrientation(LinearLayout.VERTICAL);
            view.setFocusable(true);
            view.setMinimumHeight(dp(48));
            view.setOnClickListener(v -> select(firstVisible + slot));

            frame.setPadding(dp(3), dp(3), dp(3), dp(3));
            view.addView(frame, new LinearLayout.LayoutParams(MATCH, dp(118)));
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
            resolved = false;
            image.setImageDrawable(null);
            placeholder.setVisibility(View.VISIBLE);
            numeral.setText(String.format(context.getResources().getConfiguration().getLocales().get(0),
                    "%d", page + 1));
            view.setContentDescription(context.getString(R.string.reader_page_label,
                    page + 1, selection.pageCount));
        }

        void setSelected(boolean selected) {
            view.setSelected(selected);
            frame.setBackground(Ui.rounded(Ui.surfaceHigh(context), dp(8),
                    Ui.accent(context), selected ? dp(2) : 0));
            check.setVisibility(selected ? View.VISIBLE : View.GONE);
            numeral.setTextColor(selected ? Ui.accent(context) : Ui.text(context));
        }

        void showPreview(Bitmap bitmap) {
            resolved = true;
            image.setImageBitmap(bitmap);
            placeholder.setVisibility(bitmap == null ? View.VISIBLE : View.INVISIBLE);
        }
    }
}
