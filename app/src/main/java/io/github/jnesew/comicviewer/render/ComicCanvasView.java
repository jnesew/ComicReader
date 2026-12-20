package io.github.jnesew.comicviewer.render;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.OverScroller;

import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.util.PageLayoutEngine;
import io.github.jnesew.comicviewer.util.SpreadPageLayout;
import io.github.jnesew.comicviewer.util.WidePageSplit;
import io.github.jnesew.comicviewer.util.Ui;
import io.github.jnesew.comicviewer.util.ZoomGestureGate;

import java.util.ArrayList;
import java.util.List;
import java.util.Collections;

/** Touch-first page and continuous canvas with tile-backed rendering. */
public final class ComicCanvasView extends View {
    public interface Listener {
        void onReaderPositionChanged(String documentKey, int page, float pageRatio);
        void onReaderZoomChanged(String mode, float zoom);
        void onNavigateRequested(int delta);
        void onChromeToggleRequested();
        void onContinuousBoundaryApproached(int direction);
        void onContinuousBoundaryRetry(int direction);
        void onContinuousReadingCompleted(String documentKey);
        void onContinuousIssueCrossedByScroll(String previousKey, String nextKey);
        void onUnavailableRetry(String documentKey);
    }

    public static final class ContinuousDocument {
        public final String key;
        public final String title;
        public final TileRenderer renderer;
        public final List<PageInfo> pages;

        public ContinuousDocument(
                String key, String title, TileRenderer renderer, List<PageInfo> pages) {
            this.key = key == null ? "" : key;
            this.title = title == null ? "" : title;
            this.renderer = renderer;
            this.pages = pages;
        }
    }

    public static final String FIT_WIDTH = "fit_width";
    public static final String FIT_PAGE = "fit_page";
    public static final String MANUAL = "manual";
    public static final String SINGLE = "single";
    public static final String SPREAD = "spread";
    public static final String CONTINUOUS = "continuous";

    private final GestureDetector gestureDetector;
    private final ScaleGestureDetector scaleDetector;
    private final OverScroller scroller;
    private boolean forwardFling;
    private final ZoomGestureGate zoomGestureGate = new ZoomGestureGate();
    private final PageLayoutEngine continuousLayout = new PageLayoutEngine();
    private final SpreadPageLayout spreadLayout = new SpreadPageLayout();
    private final RectF destination = new RectF();
    private final RectF clip = new RectF();
    private final Paint separatorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint separatorLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private TileRenderer renderer;
    private PageInfo configuredSinglePage;
    private boolean firstDocumentDraw;
    private List<PageInfo> pages = Collections.emptyList();
    private List<PageInfo> continuousSnapshot = Collections.emptyList();
    private List<ContinuousDocument> continuousDocuments = Collections.emptyList();
    private ContinuousPageMap pageMap = new ContinuousPageMap(Collections.emptyList());
    private float[] continuousExtraBefore = new float[0];
    private String topBoundaryText = "";
    private String bottomBoundaryText = "";
    private boolean topBoundaryRetry;
    private boolean bottomBoundaryRetry;
    private boolean topApproachSent;
    private boolean bottomApproachSent;
    private Listener listener;
    private int page;
    private float pageRatio;
    private boolean continuous;
    private boolean spread;
    private boolean splitWidePages;
    private boolean secondHalf;
    private WidePageSplit.Crop splitCrop;
    private boolean tapZones = true;
    private boolean rightToLeft;
    private String bufferingLevel = BufferingPolicy.STANDARD;
    private RenderTuning renderTuning = RenderTuning.READER;
    private RenderMetrics renderMetrics;
    private int travelDirection = 1;
    private double lastCoverageScroll = Double.NaN;
    private double lastPrefetchScroll;
    private final java.util.Set<TileRenderer> prefetchOwners = new java.util.HashSet<>();
    private final java.util.Set<TileRenderer> visibleOwners = new java.util.HashSet<>();
    private int canvasColor = Color.BLACK;

    // Paged transform. zoom is a multiplier relative to fit-width.
    private String zoomMode = FIT_WIDTH;
    private float zoom = 1f;
    private float singleScale = 1f;
    private float singleX;
    private float singleY;

    // Continuous transform.
    private float continuousZoom = 1f;
    private double documentScroll;
    private double flingStartScroll;
    private float continuousPanX;
    private float pinchStartZoom = 1f;
    private final float pageGap;
    private final float issueSeparatorHeight;
    private final float boundaryHeight;

    private int pendingRestorePage;
    private float pendingRestoreRatio;
    private boolean pendingRestore;

    public ComicCanvasView(Context context) {
        this(context, null);
    }

    public ComicCanvasView(Context context, AttributeSet attributes) {
        super(context, attributes);
        setFocusable(true);
        setClickable(true);
        setContentDescription(context.getString(R.string.reader_default_title));
        pageGap = Ui.dp(context, 8);
        issueSeparatorHeight = Ui.dp(context, 72);
        boundaryHeight = Ui.dp(context, 58);
        separatorPaint.setColor(Color.rgb(215, 221, 233));
        separatorPaint.setTextSize(Ui.dp(context, 14));
        separatorPaint.setTextAlign(Paint.Align.CENTER);
        separatorLinePaint.setColor(Color.rgb(85, 91, 104));
        separatorLinePaint.setStrokeWidth(Math.max(1f, Ui.dp(context, 1)));
        scroller = new OverScroller(context);
        gestureDetector = new GestureDetector(context, new Gestures());
        scaleDetector = new ScaleGestureDetector(context, new Scaling());
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Explicit experiment seam; ordinary readers never enable it. Call on the main thread. */
    public void setRenderExperiment(RenderTuning tuning, RenderMetrics metrics) {
        renderTuning = tuning;
        renderMetrics = metrics;
    }

    public void setBufferingLevel(String level) {
        String normalized = BufferingPolicy.normalize(level);
        if (bufferingLevel.equals(normalized)) return;
        bufferingLevel = normalized;
        if (renderer != null) renderer.cancelPrefetch();
        for (ContinuousDocument item : continuousDocuments) {
            if (item.renderer != null) item.renderer.cancelPrefetch();
        }
        postInvalidateOnAnimation();
    }

    public void setDocument(TileRenderer renderer, List<PageInfo> pages, ReadingProgress progress) {
        setDocument(renderer, pages, progress, false, false);
    }

    public void setDocument(TileRenderer renderer, List<PageInfo> pages, ReadingProgress progress,
            boolean splitWidePages, boolean openAtEnd) {
        scroller.forceFinished(true);
        this.splitWidePages = splitWidePages;
        secondHalf = openAtEnd;
        splitCrop = null;
        updatePrefetchOwners(Collections.emptySet());
        updateVisibleOwners(Collections.emptySet());
        travelDirection = 1;
        lastCoverageScroll = Double.NaN;
        this.renderer = renderer;
        firstDocumentDraw = true;
        this.pages = pages;
        this.page = clamp(progress.page, 0, Math.max(0, pages.size() - 1));
        this.pageRatio = clamp(progress.scrollRatio, 0f, 1f);
        this.continuous = CONTINUOUS.equals(progress.readingMode);
        this.spread = SPREAD.equals(progress.readingMode);
        if (continuous) {
            installContinuousDocuments(Collections.singletonList(new ContinuousDocument(
                    progress.uri, progress.title, renderer, pages)));
        } else {
            clearContinuousDocuments();
        }
        if (spread) {
            spreadLayout.calculate(pages);
            this.page = spreadLayout.anchorFor(this.page);
        }
        zoomGestureGate.setLocked(progress.zoomGesturesLocked);
        if (continuous) {
            continuousZoom = clamp(progress.zoom, 0.6f, 5f);
            zoomMode = CONTINUOUS;
            zoom = continuousZoom;
        } else {
            zoomMode = switch (progress.zoomMode) {
                case FIT_PAGE, MANUAL -> progress.zoomMode;
                default -> FIT_WIDTH;
            };
            zoom = clamp(progress.zoom, 0.1f, 12f);
        }
        pendingRestorePage = page;
        pendingRestoreRatio = pageRatio;
        pendingRestore = true;
        relayoutDocument();
        lastPrefetchScroll = documentScroll;
        invalidate();
    }

    public void clearDocument() {
        splitWidePages = false;
        secondHalf = false;
        splitCrop = null;
        updatePrefetchOwners(Collections.emptySet());
        updateVisibleOwners(Collections.emptySet());
        renderer = null;
        configuredSinglePage = null;
        pages = Collections.emptyList();
        clearContinuousDocuments();
        spreadLayout.calculate(pages);
        scroller.forceFinished(true);
        invalidate();
    }

    /** Relayout around the current reading anchor after background page dimensions arrive. */
    public void onPageInfoChanged() {
        if (pages.isEmpty()) return;
        // The index publishes immutable PageInfo instances. Other pages cannot change a
        // single page's crop or scale, and recentering it would also disturb manual panning.
        if (!continuous && !spread && pages.get(page) == configuredSinglePage) return;
        int anchorPage = page;
        float anchorRatio = pageRatio;
        if (spread) {
            spreadLayout.calculate(pages);
            anchorPage = spreadLayout.anchorFor(anchorPage);
            page = anchorPage;
        }
        if (getWidth() <= 0 || getHeight() <= 0) return;
        if (continuous) relayoutContinuousAround(anchorPage, anchorRatio);
        else configurePaged(anchorRatio);
        invalidate();
    }

    public int page() {
        return continuous ? localPageFor(page) : page;
    }

    public float pageRatio() {
        return pageRatio;
    }

    public boolean isContinuous() {
        return continuous;
    }

    public boolean isSpread() {
        return spread;
    }

    public String readingMode() {
        if (continuous) return CONTINUOUS;
        return spread ? SPREAD : SINGLE;
    }

    public int pageEnd() {
        if (continuous) return localPageFor(page);
        return spread ? spreadLayout.endFor(page) : page;
    }

    public int navigationTarget(int delta) {
        if (pages.isEmpty()) return 0;
        if (continuous) {
            int local = localPageFor(page);
            int issue = issueFor(page);
            int count = issue >= 0 && issue < continuousDocuments.size()
                    ? continuousDocuments.get(issue).pages.size() : pages.size();
            return clamp(local + delta, 0, Math.max(0, count - 1));
        }
        if (!spread) {
            return clamp(page + delta, 0, pages.size() - 1);
        }
        return spreadLayout.adjacentAnchor(page, delta);
    }

    private WidePageSplit.Position adjacentPagedPosition(int delta) {
        if (!usesWidePageSplit()) return new WidePageSplit.Position(navigationTarget(delta), false);
        return WidePageSplit.adjacent(page, secondHalf, splitCrop != null, pages.size(), delta);
    }

    public boolean canMovePaged(int delta) {
        if (continuous || pages.isEmpty()) return false;
        WidePageSplit.Position target = adjacentPagedPosition(delta);
        return target.page() != page || (splitCrop != null && target.secondHalf() != secondHalf);
    }

    public void movePaged(int delta) {
        if (!canMovePaged(delta)) return;
        WidePageSplit.Position target = adjacentPagedPosition(delta);
        if (delta != 0) travelDirection = Integer.signum(delta);
        showPage(target.page(), 0f, target.secondHalf());
    }

    /** Read-only benchmark observation; call on the UI thread. */
    public boolean isMotionRunning() { return !scroller.isFinished(); }

    /** Read-only benchmark observation in display pixels; call on the UI thread. */
    public double continuousScrollPosition() { return documentScroll; }

    public boolean isAtDocumentEnd() {
        if (pages.isEmpty()) return false;
        if (!continuous) return pageEnd() >= pages.size() - 1 &&
                (splitCrop == null || secondHalf);
        int issue = issueFor(page);
        if (issue < 0) return false;
        int end = pageMap.end(issue);
        double bottom = continuousLayout.top(end) + continuousLayout.height(end) + pageGap;
        double maximum = Math.max(continuousLayout.top(pageMap.start(issue)),
                bottom - Math.max(1, getHeight()));
        return documentScroll >= maximum - 1f;
    }

    public boolean isAtDocumentStart() {
        if (pages.isEmpty()) return false;
        if (!continuous) return page == 0 &&
                (splitCrop == null || !secondHalf);
        int issue = issueFor(page);
        return issue >= 0 && documentScroll <= continuousLayout.top(
                pageMap.start(issue)) + 1f;
    }

    /** Traversal order comes from the displayed page map even in right-to-left reading. */
    public boolean crossedBackwardFrom(String previousKey) {
        return continuous && pageMap.globalPageFor(previousKey, 0, page) > page;
    }

    public String continuousDocumentKey() {
        int issue = issueFor(page);
        return issue >= 0 && issue < continuousDocuments.size()
                ? continuousDocuments.get(issue).key : "";
    }

    /** Diagnostic navigation using the same document/local-page anchor policy as restoration. */
    public void showContinuousAnchor(String documentKey, int localPage, float ratio) {
        if (!continuous || pages.isEmpty()) return;
        ContinuousPageMap.Position position = pageMap.restore(
                new ContinuousPageMap.Anchor(documentKey, localPage, ratio), page);
        showGlobalPage(position.page(), position.ratio());
    }

    /** A hardware-key reading step, in screen pixels, with overlap across page boundaries. */
    public boolean scrollContinuousViewport(int direction) {
        if (!continuous || pages.isEmpty() || direction == 0 || getHeight() <= 0) return false;
        scroller.forceFinished(true);
        String previousKey = continuousDocumentKey();
        double previousScroll = documentScroll;
        documentScroll = clampScroll(documentScroll + Math.signum(direction) * getHeight() * 0.9d);
        updateContinuousPosition();
        notifyUserScrolledForward(previousKey, direction > 0 && documentScroll > previousScroll);
        invalidate();
        return Math.abs(documentScroll - previousScroll) > 0.01d;
    }

    public boolean moveContinuousPage(int delta) {
        if (!continuous || pages.isEmpty() || delta == 0) return false;
        int issue = issueFor(page);
        int local = localPageFor(page);
        if (issue < 0) return false;
        if (delta < 0 && local == 0 && !isAtDocumentStart()) return false;
        if (delta > 0 && local == continuousDocuments.get(issue).pages.size() - 1 &&
                !isAtDocumentEnd()) return false;
        int target = page + (delta > 0 ? 1 : -1);
        if (target < 0 || target >= pages.size()) return false;
        int targetIssue = issueFor(target);
        if (delta < 0 && targetIssue != issue) {
            showContinuousIssueEnd(targetIssue);
        } else {
            showGlobalPage(target, 0f);
        }
        return true;
    }

    public void setContinuousDocuments(
            List<ContinuousDocument> documents,
            String anchorKey,
            int anchorPage,
            float anchorRatio) {
        if (!continuous || documents == null || documents.isEmpty()) return;
        scroller.forceFinished(true);
        installContinuousDocuments(documents);
        restoreContinuousAnchor(anchorKey, anchorPage, anchorRatio, false);
    }

    /** Indexing replaces immutable dimensions, never the installed issue order or page counts. */
    public void refreshContinuousPageInfo(TileRenderer owner) {
        if (!continuous) return;
        for (int issue = 0; issue < continuousDocuments.size(); issue++) {
            ContinuousDocument document = continuousDocuments.get(issue);
            if (document.renderer != owner) continue;
            int start = pageMap.start(issue);
            boolean resized = false;
            for (int local = 0; local < document.pages.size(); local++) {
                PageInfo latest = document.pages.get(local);
                PageInfo previous = continuousSnapshot.get(start + local);
                if (latest == previous) continue;
                continuousSnapshot.set(start + local, latest);
                resized |= previous.width != latest.width || previous.height != latest.height;
            }
            if (resized) restoreContinuousAnchor(continuousDocumentKey(), page(), pageRatio, true);
            return;
        }
    }

    private void restoreContinuousAnchor(String anchorKey, int anchorPage, float anchorRatio,
            boolean preserveMotion) {
        double oldScroll = documentScroll;
        ContinuousPageMap.Position restored = pageMap.restore(
                new ContinuousPageMap.Anchor(anchorKey, anchorPage, anchorRatio), page);
        page = restored.page();
        pageRatio = restored.ratio();
        pendingRestorePage = page;
        pendingRestoreRatio = pageRatio;
        pendingRestore = true;
        relayoutDocument();
        if (preserveMotion && !scroller.isFinished()) flingStartScroll += documentScroll - oldScroll;
        // Adopting/prepending issues moves layout coordinates, not the reader's direction.
        lastPrefetchScroll = documentScroll;
        invalidate();
    }

    public void setContinuousBoundary(
            int direction, String text, boolean retry) {
        if (direction < 0) {
            topBoundaryText = text == null ? "" : text;
            topBoundaryRetry = retry;
        } else {
            bottomBoundaryText = text == null ? "" : text;
            bottomBoundaryRetry = retry;
        }
        invalidate();
    }

    public String zoomMode() {
        return continuous ? CONTINUOUS : zoomMode;
    }

    public float zoom() {
        return continuous ? continuousZoom : zoom;
    }

    public boolean zoomGesturesLocked() {
        return zoomGestureGate.isLocked();
    }

    public void setZoomGesturesLocked(boolean locked) {
        zoomGestureGate.setLocked(locked);
    }

    public void setTapZones(boolean enabled) {
        tapZones = enabled;
    }

    public void setRightToLeft(boolean enabled) {
        boolean changed = rightToLeft != enabled;
        if (changed && renderer != null) renderer.cancelPrefetch();
        rightToLeft = enabled;
        if (changed && splitCrop != null) configurePaged(pageRatio);
        invalidate();
    }

    public void setSplitWidePages(boolean enabled) {
        if (splitWidePages == enabled) return;
        splitWidePages = enabled;
        secondHalf = false;
        scroller.forceFinished(true);
        if (renderer != null) renderer.cancelPrefetch();
        if (!continuous) configurePaged(pageRatio);
        invalidate();
    }

    private boolean usesWidePageSplit() {
        return splitWidePages && !spread && !continuous && renderer != null &&
                !renderer.isUnavailable() && !renderer.usesRenderedTiles();
    }

    public void setCanvasColor(int color) {
        canvasColor = color;
        int brightness = (Color.red(color) * 299 + Color.green(color) * 587 +
                Color.blue(color) * 114) / 1000;
        separatorPaint.setColor(brightness >= 150
                ? Color.rgb(42, 45, 52) : Color.rgb(215, 221, 233));
        separatorLinePaint.setColor(brightness >= 150
                ? Color.rgb(130, 126, 118) : Color.rgb(85, 91, 104));
        invalidate();
    }

    public void setReadingMode(String requestedMode) {
        String normalized = switch (requestedMode) {
            case CONTINUOUS -> CONTINUOUS;
            case SPREAD -> SPREAD;
            default -> SINGLE;
        };
        if (readingMode().equals(normalized) || pages.isEmpty()) return;
        if (renderer != null) renderer.cancelPrefetch();
        for (ContinuousDocument item : continuousDocuments) item.renderer.cancelPrefetch();
        int anchorPage = page;
        float anchorRatio = pageRatio;
        continuous = CONTINUOUS.equals(normalized);
        spread = SPREAD.equals(normalized);
        secondHalf = false;
        splitCrop = null;
        if (spread) {
            spreadLayout.calculate(pages);
            anchorPage = spreadLayout.anchorFor(anchorPage);
            page = anchorPage;
        }
        scroller.forceFinished(true);
        if (continuous) {
            continuousZoom = 1f;
            zoomMode = CONTINUOUS;
            zoom = 1f;
        } else {
            zoomMode = FIT_WIDTH;
            zoom = 1f;
        }
        pendingRestorePage = anchorPage;
        pendingRestoreRatio = anchorRatio;
        pendingRestore = true;
        relayoutDocument();
        notifyZoom();
        notifyPosition();
        invalidate();
    }

    public void showPage(int targetPage, float restoreRatio) {
        showPage(targetPage, restoreRatio, false);
    }

    private void showPage(int targetPage, float restoreRatio, boolean secondHalf) {
        if (pages.isEmpty()) return;
        this.secondHalf = secondHalf;
        int currentPage = page();
        if (targetPage != currentPage) travelDirection = targetPage > currentPage ? 1 : -1;
        int target = continuous ? globalPageFor(continuousDocumentKey(), targetPage)
                : clamp(targetPage, 0, pages.size() - 1);
        if (renderer != null) {
            if (!continuous && !spread && !usesWidePageSplit()) renderer.pageTurn(page, target);
            else renderer.cancelPrefetch();
        }
        page = spread ? spreadLayout.anchorFor(target) : target;
        pageRatio = clamp(restoreRatio, 0f, 1f);
        scroller.forceFinished(true);
        if (continuous) {
            documentScroll = clampScroll(continuousLayout.positionFor(page, pageRatio));
        } else {
            configurePaged(pageRatio);
        }
        notifyPosition();
        invalidate();
    }

    public void fitWidth() {
        if (pages.isEmpty()) return;
        if (continuous) {
            continuousZoom = 1f;
            continuousPanX = 0f;
            relayoutContinuousAround(page, pageRatio);
        } else {
            pageRatio = currentSingleRatio();
            zoomMode = FIT_WIDTH;
            zoom = 1f;
            configurePaged(pageRatio);
        }
        notifyZoom();
        notifyPosition();
        invalidate();
    }

    public void fitPage() {
        if (pages.isEmpty()) return;
        if (continuous) {
            fitWidth();
            return;
        }
        zoomMode = FIT_PAGE;
        zoom = 1f;
        configurePaged(0f);
        notifyZoom();
        notifyPosition();
        invalidate();
    }

    public void actualSize() {
        if (pages.isEmpty()) return;
        if (continuous) {
            PageInfo info = pages.get(page);
            float base = contentWidth() / info.width;
            applyContinuousZoom(clamp(1f / Math.max(0.0001f, base), 0.6f, 5f),
                    getWidth() / 2f, getHeight() / 2f);
            return;
        }
        float fit = fitWidthScale();
        zoomMode = MANUAL;
        zoom = clamp(1f / Math.max(0.0001f, fit), 0.1f, 12f);
        singleScale = fit * zoom;
        centerPagedOnRatio(pageRatio);
        notifyZoom();
        notifyPosition();
        invalidate();
    }

    public void multiplyZoom(float factor) {
        if (pages.isEmpty()) return;
        if (continuous) {
            applyContinuousZoom(continuousZoom * factor, getWidth() / 2f, getHeight() / 2f);
        } else {
            applyPagedZoom(singleScale / fitWidthScale() * factor,
                    getWidth() / 2f, getHeight() / 2f);
        }
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (pages.isEmpty()) return;
        int anchorPage = page;
        float anchorRatio = pageRatio;
        relayoutDocument();
        if (continuous) relayoutContinuousAround(anchorPage, anchorRatio);
        else configurePaged(anchorRatio);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(canvasColor);
        if (renderer == null || pages.isEmpty() || getWidth() <= 0 || getHeight() <= 0) return;

        if (renderMetrics != null) renderMetrics.beginFrame(android.os.SystemClock.elapsedRealtimeNanos());
        if (continuous) drawContinuous(canvas);
        else drawPaged(canvas);
        if (renderMetrics != null) renderMetrics.endFrame();
        // Keep one traversal queued while the first visible tiles decode. Later draws
        // are driven by tile completion, independently of background index updates.
        if (firstDocumentDraw) {
            firstDocumentDraw = false;
            postInvalidateOnAnimation();
        }
    }

    private void drawPaged(Canvas canvas) {
        updateVisibleOwners(Collections.singleton(renderer));
        clip.set(0f, 0f, getWidth(), getHeight());
        if (!spread || spreadLayout.endFor(page) == page) {
            PageInfo info = pages.get(page);
            float sourceLeft = splitCrop == null ? 0f : splitCrop.left() * singleScale;
            destination.set(singleX - sourceLeft, singleY,
                    singleX - sourceLeft + info.width * singleScale,
                    singleY + info.height * singleScale);
            if (splitCrop == null) {
                renderer.drawPages(canvas, Collections.singletonList(
                        new TileRenderer.PageRequest(page, destination, clip)));
            } else if (clip.intersect(singleX, singleY,
                    singleX + splitCrop.width() * singleScale, destination.bottom)) {
                // Source tiles and budget stay on the original image. The canvas clip hides the
                // portion of any tile that straddles the dividing line.
                int save = canvas.save();
                try {
                    canvas.clipRect(clip);
                    renderer.drawPages(canvas, Collections.singletonList(
                            new TileRenderer.PageRequest(page, destination, clip)));
                } finally {
                    canvas.restoreToCount(save);
                }
            }
            prefetchPaged();
            return;
        }

        int leftPage = spreadLayout.leftPage(page, rightToLeft);
        int rightPage = spreadLayout.rightPage(page, rightToLeft);
        float sourceHeight = pagedSourceHeight();
        float leftWidth = normalizedPageWidth(leftPage, sourceHeight) * singleScale;
        float rightWidth = normalizedPageWidth(rightPage, sourceHeight) * singleScale;
        float height = sourceHeight * singleScale;
        destination.set(singleX, singleY, singleX + leftWidth, singleY + height);
        TileRenderer.PageRequest left = new TileRenderer.PageRequest(leftPage, destination, clip);
        float rightX = singleX + leftWidth + pageGap;
        destination.set(rightX, singleY, rightX + rightWidth, singleY + height);
        renderer.drawPages(canvas, java.util.Arrays.asList(left,
                new TileRenderer.PageRequest(rightPage, destination, clip)));
        prefetchPaged();
    }

    private void prefetchPaged() {
        // The normal lookahead projects whole pages. Don't speculate on hidden halves.
        if (usesWidePageSplit() || BufferingPolicy.lookaheadViewports(bufferingLevel) == 0) return;
        if (renderTuning.prioritized) {
            updatePrefetchOwners(Collections.singleton(renderer));
            prefetchPagedCandidates();
            return;
        }
        if (renderTuning.byteLookahead) { prefetchPagedCandidates(); return; }
        int next = navigationTarget(1);
        if (next == page || next < 0 || next >= pages.size()) return;
        ArrayList<TileRenderer.PageRequest> requests = new ArrayList<>();
        projectPagedFrame(requests, next, 0, false, BufferingPolicy.HIGH.equals(bufferingLevel));
        renderer.prefetchPages(requests,
                (((long) page) << 32) ^ Float.floatToIntBits(zoom) ^
                        (((long) getWidth()) << 16) ^ getHeight() ^
                        (rightToLeft ? 0x512L : 0L) ^ (spread ? 0x924L : 0L) ^
                        zoomMode.hashCode(),
                BufferingPolicy.queuedTiles(bufferingLevel));
    }

    private void prefetchPagedCandidates() {
        ArrayList<TileRenderer.PageRequest> requests = new ArrayList<>();
        int target = page;
        // Probe only. After a reverse jump to the beginning there is just
        // one possible in-document turn. Never change the navigation direction.
        int direction = !spread && page == 0 &&
                renderTuning.turnExperiment == RenderTuning.TurnExperiment.PREDICT_AT_START
                ? 1 : travelDirection;
        int frames = renderTuning.prioritized ? 1 : 6;
        for (int frame = 0; frame < frames; frame++) {
            int next = spread ? spreadLayout.adjacentAnchor(target, direction)
                    : clamp(target + direction, 0, pages.size() - 1);
            if (next == target) break;
            target = next;
            projectPagedFrame(requests, target, frame, renderTuning.prioritized, true);
        }
        long signature = (((long) page) << 32) ^ Float.floatToIntBits(zoom) ^
                (((long) getWidth()) << 16) ^ getHeight() ^ (direction < 0 ? 0x191L : 0) ^
                (rightToLeft ? 0x512L : 0) ^ (spread ? 0x924L : 0) ^ zoomMode.hashCode();
        if (requests.isEmpty()) renderer.cancelPlan();
        else renderer.prefetchPages(requests, signature, BufferingPolicy.queuedTiles(bufferingLevel));
    }

    private void projectPagedFrame(List<TileRenderer.PageRequest> requests, int target,
            int frame, boolean centered, boolean bothPages) {
        int end = spread ? spreadLayout.endFor(target) : target;
        float height = Math.max(pages.get(target).height, pages.get(end).height);
        int left = spread ? spreadLayout.leftPage(target, rightToLeft) : target;
        int right = spread ? spreadLayout.rightPage(target, rightToLeft) : target;
        float leftWidth = end == target ? pages.get(target).width : normalizedPageWidth(left, height);
        float rightWidth = end == target ? 0 : normalizedPageWidth(right, height);
        float gap = end == target ? 0 : pageGap;
        float scale = pagedScale(leftWidth + rightWidth, height, gap);
        float x = centered ? (getWidth() - ((leftWidth + rightWidth) * scale + gap)) / 2f : 0f;
        float y = centered ? initialPagedY(height * scale, 0f) : 0f;
        RectF viewport = new RectF(0, 0, getWidth(), getHeight());
        for (int index = target; index <= (bothPages ? end : target); index++) {
            boolean onRight = index == right && end != target;
            float origin = x + (onRight ? leftWidth * scale + gap : 0f);
            float width = (onRight ? rightWidth : leftWidth) * scale;
            requests.add(new TileRenderer.PageRequest(index,
                    new RectF(origin, y, origin + width, y + height * scale), viewport, frame));
        }
    }

    private void drawContinuous(Canvas canvas) {
        if (continuousLayout.size() == 0) return;
        // Intersecting tiles already extend beyond the viewport to their grid edges.
        // Avoid spending the visible-frame budget on extra offscreen raster/PDF tiles.
        int first = continuousLayout.pageAt(documentScroll);
        int last = continuousLayout.pageAt(documentScroll + getHeight());
        float pageWidth = contentWidth() * continuousZoom;
        float x = (getWidth() - pageWidth) / 2f + continuousPanX;
        clip.set(0f, 0f, getWidth(), getHeight());
        drawContinuousLabels(canvas, first, last);
        java.util.Map<TileRenderer, List<TileRenderer.PageRequest>> requests =
                new java.util.LinkedHashMap<>();
        for (int index = first; index <= last; index++) {
            float top = (float) (continuousLayout.top(index) - documentScroll);
            destination.set(x, top, x + pageWidth, top + continuousLayout.height(index));
            TileRenderer pageRenderer = rendererForPage(index);
            if (pageRenderer != null) {
                requests.computeIfAbsent(pageRenderer, key -> new ArrayList<>()).add(
                        new TileRenderer.PageRequest(
                        index < pageMap.size() ? pageMap.localPageFor(index) : index,
                        destination,
                        clip));
            }
        }
        updateVisibleOwners(requests.keySet());
        boolean fastMotion = false;
        TileRenderer incoming = null;
        boolean holdPrefetch = false;
        RenderTuning.Experiment experiment = renderTuning.experiment;
        if (experiment == RenderTuning.Experiment.COVERAGE || experiment == RenderTuning.Experiment.TRANSITION
                || experiment == RenderTuning.Experiment.BOUNDARY) {
            double delta = documentScroll - lastCoverageScroll;
            lastCoverageScroll = documentScroll;
            fastMotion = Math.abs(delta) > getHeight() / 24.0;
            if (fastMotion && experiment == RenderTuning.Experiment.TRANSITION && requests.size() > 1)
                incoming = rendererForPage(delta > 0 ? last : first);
            if (fastMotion && experiment == RenderTuning.Experiment.BOUNDARY) {
                int edge = delta > 0 ? last : first;
                double distance = delta > 0
                        ? continuousLayout.top(edge) + continuousLayout.height(edge) - documentScroll - getHeight()
                        : documentScroll - continuousLayout.top(edge);
                holdPrefetch = (delta > 0 ? edge + 1 < continuousLayout.size() : edge > 0)
                        && distance <= getHeight() * .5;
                // Re-evaluate the hold even if this was the last motion event.
                if (holdPrefetch) postInvalidateOnAnimation();
            }
        }
        TileRenderer.drawFrame(canvas, requests, fastMotion, incoming);
        prefetchContinuous(holdPrefetch);
    }

    private void prefetchContinuous(boolean holdPrefetch) {
        int ahead = BufferingPolicy.lookaheadViewports(bufferingLevel);
        if (ahead == 0) return;
        if (renderTuning.byteLookahead || renderTuning.prioritized) { prefetchContinuousCandidates(holdPrefetch); return; }
        float height = getHeight();
        double end = Math.min(continuousLayout.documentHeight(),
                documentScroll + height * (1f + ahead));
        double start = Math.max(0f,
                documentScroll - height * BufferingPolicy.behindViewports(bufferingLevel));
        float pageWidth = contentWidth() * continuousZoom;
        float x = (getWidth() - pageWidth) / 2f + continuousPanX;
        java.util.Map<TileRenderer, List<TileRenderer.PageRequest>> nearby =
                new java.util.LinkedHashMap<>();
        if (start < documentScroll) {
            addOffscreenPages(nearby, start, documentScroll, x, pageWidth,
                    new RectF(0f, -height * BufferingPolicy.behindViewports(bufferingLevel),
                            getWidth(), 0f));
        }
        addOffscreenPages(nearby, Math.min(continuousLayout.documentHeight(),
                documentScroll + height), end, x, pageWidth,
                new RectF(0f, height, getWidth(), height * (ahead + 1)));
        long signature = (((long) (documentScroll / Math.max(1f, height / 2f))) << 32) ^
                Float.floatToIntBits(continuousZoom) ^ (((long) getWidth()) << 16) ^
                pageMap.size();
        for (java.util.Map.Entry<TileRenderer, List<TileRenderer.PageRequest>> item :
                nearby.entrySet()) {
            item.getKey().prefetchPages(item.getValue(), signature,
                    BufferingPolicy.queuedTiles(bufferingLevel));
        }
    }

    private void prefetchContinuousCandidates(boolean holdPrefetch) {
        float height = getHeight();
        if (Math.abs(documentScroll - lastPrefetchScroll) > height * .1) {
            travelDirection = documentScroll > lastPrefetchScroll ? 1 : -1;
            lastPrefetchScroll = documentScroll;
        }
        float pageWidth = contentWidth() * continuousZoom;
        float x = (getWidth() - pageWidth) / 2 + continuousPanX;
        java.util.Map<TileRenderer, List<TileRenderer.PageRequest>> nearby = new java.util.LinkedHashMap<>();
        int examined = 0;
        int frames = renderTuning.prioritized ? BufferingPolicy.lookaheadViewports(bufferingLevel) : 6;
        // Tall pages and PDFs prepare one approaching band within the shared allowance.
        TileRenderer current = rendererForPage(page);
        boolean tall = continuousLayout.height(page) > height * 3f;
        boolean rendered = current != null && current.usesRenderedTiles();
        if (renderTuning.prioritized && (tall || rendered)) frames = 1;
        for (int frame = 0; frame < frames && examined < 128; frame++) {
            double start = travelDirection > 0 ? documentScroll + height * (1 + frame)
                    : documentScroll - height * (1 + frame);
            double end = start + height;
            if (end <= 0 || start >= continuousLayout.documentHeight()) break;
            double boundedStart = Math.max(0, start);
            double boundedEnd = Math.min(continuousLayout.documentHeight(), end);
            int first = continuousLayout.pageAt(boundedStart);
            int last = continuousLayout.pageAt(boundedEnd);
            for (int offset = 0; offset <= last - first && examined++ < 128; offset++) {
                int index = renderTuning.prioritized && travelDirection < 0 ? last - offset : first + offset;
                if (renderTuning.prioritized && frame > 0 &&
                        continuousLayout.height(index) > height * 3f) continue;
                TileRenderer owner = rendererForPage(index);
                if (owner == null || owner.isUnavailable()) continue;
                float top = (float) (continuousLayout.top(index) - documentScroll);
                nearby.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(
                        new TileRenderer.PageRequest(index < pageMap.size() ? pageMap.localPageFor(index) : index,
                                new RectF(x, top, x + pageWidth, top + continuousLayout.height(index)),
                                new RectF(0, (float) (boundedStart - documentScroll), getWidth(),
                                        (float) (boundedEnd - documentScroll)), frame,
                                renderTuning.prioritized && travelDirection < 0));
            }
        }
        long signature = (((long) (documentScroll / Math.max(1, height / 2))) << 32) ^
                Float.floatToIntBits(continuousZoom) ^ (((long) getWidth()) << 16) ^ pageMap.size() ^
                (travelDirection < 0 ? 0x191L : 0) ^ Float.floatToIntBits(continuousPanX) ^ getHeight();
        if (renderTuning.prioritized) {
            updatePrefetchOwners(nearby.keySet());
            if (renderTuning.experiment == RenderTuning.Experiment.BOUNDARY) {
                for (TileRenderer owner : nearby.keySet()) owner.holdPrefetch(holdPrefetch);
            }
            TileRenderer.prefetchFrames(nearby, signature, BufferingPolicy.queuedTiles(bufferingLevel),
                    tall && !rendered ? current : null);
            return;
        }
        for (java.util.Map.Entry<TileRenderer, List<TileRenderer.PageRequest>> item : nearby.entrySet()) {
            item.getKey().prefetchPages(item.getValue(), signature, BufferingPolicy.queuedTiles(bufferingLevel));
        }
    }

    private void updatePrefetchOwners(java.util.Set<TileRenderer> active) {
        if (prefetchOwners.equals(active)) return;
        for (TileRenderer owner : prefetchOwners) {
            if (!active.contains(owner)) owner.cancelPrefetch();
        }
        prefetchOwners.clear();
        prefetchOwners.addAll(active);
    }

    private void updateVisibleOwners(java.util.Set<TileRenderer> active) {
        if (visibleOwners.equals(active)) return;
        for (TileRenderer owner : visibleOwners) {
            if (!active.contains(owner)) owner.clearVisibleRequests();
        }
        visibleOwners.clear();
        visibleOwners.addAll(active);
    }

    private void addOffscreenPages(
            java.util.Map<TileRenderer, List<TileRenderer.PageRequest>> requests,
            double start, double end, float x, float width, RectF requestedClip) {
        if (end <= start || continuousLayout.size() == 0) return;
        int first = continuousLayout.pageAt(start);
        int last = continuousLayout.pageAt(end);
        for (int index = first; index <= last; index++) {
            TileRenderer pageRenderer = rendererForPage(index);
            if (pageRenderer == null || pageRenderer.isUnavailable()) continue;
            float top = (float) (continuousLayout.top(index) - documentScroll);
            RectF future = new RectF(x, top, x + width,
                    top + continuousLayout.height(index));
            requests.computeIfAbsent(pageRenderer, key -> new ArrayList<>()).add(
                    new TileRenderer.PageRequest(
                            index < pageMap.size() ? pageMap.localPageFor(index) : index,
                            future, requestedClip));
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            zoomGestureGate.resetTouch();
        }
        boolean scaled = scaleDetector.onTouchEvent(event);
        boolean gestured = gestureDetector.onTouchEvent(event);
        if (event.getActionMasked() == MotionEvent.ACTION_UP ||
                event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            notifyPosition();
            zoomGestureGate.resetTouch();
        }
        return scaled || gestured || super.onTouchEvent(event);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_CLASS_POINTER) != 0 &&
                event.getAction() == MotionEvent.ACTION_SCROLL) {
            float wheel = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if ((event.getMetaState() & KeyEvent.META_CTRL_ON) != 0) {
                multiplyZoom(wheel > 0 ? 1.12f : 1f / 1.12f);
            } else if (continuous) {
                documentScroll = clampScroll(documentScroll - wheel * Ui.dp(getContext(), 72));
                updateContinuousPosition();
                invalidate();
            } else {
                singleY += wheel * Ui.dp(getContext(), 72);
                clampSingleOffsets();
                pageRatio = currentSingleRatio();
                notifyPosition();
                invalidate();
            }
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public void computeScroll() {
        if (!scroller.computeScrollOffset()) return;
        if (continuous) {
            String previousKey = continuousDocumentKey();
            double previousScroll = documentScroll;
            documentScroll = clampScroll(flingStartScroll + scroller.getCurrY());
            updateContinuousPosition();
            notifyUserScrolledForward(previousKey, forwardFling && documentScroll > previousScroll);
        } else {
            singleX = -scroller.getCurrX();
            singleY = -scroller.getCurrY();
            clampSingleOffsets();
            pageRatio = currentSingleRatio();
            notifyPosition();
        }
        postInvalidateOnAnimation();
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    private void relayoutDocument() {
        if (getWidth() <= 0 || pages.isEmpty()) return;
        if (continuous) {
            calculateContinuousLayout();
            if (pendingRestore) {
                documentScroll = clampScroll(
                        continuousLayout.positionFor(pendingRestorePage, pendingRestoreRatio));
                pendingRestore = false;
            } else {
                documentScroll = clampScroll(documentScroll);
            }
            clampContinuousPan();
            updateContinuousPosition();
        } else {
            configurePaged(pendingRestore ? pendingRestoreRatio : pageRatio);
            pendingRestore = false;
        }
    }

    private void configurePaged(float restoreRatio) {
        configuredSinglePage = !spread && !pages.isEmpty() ? pages.get(page) : null;
        splitCrop = null;
        if (!pages.isEmpty() && usesWidePageSplit()) {
            PageInfo info = pages.get(page);
            // Estimated or unreadable dimensions are never evidence of a wide image.
            // Read the whole physical page until known dimensions arrive.
            if (WidePageSplit.canSplit(info)) {
                splitCrop = WidePageSplit.crop(info.width, rightToLeft, secondHalf);
            }
        }
        if (pages.isEmpty() || getWidth() <= 0 || getHeight() <= 0) return;
        singleScale = pagedScale(pagedSourceWidth(), pagedSourceHeight(), pagedScreenGap());
        centerPagedOnRatio(restoreRatio);
    }

    private float pagedScale(float width, float height, float gap) {
        float fit = Math.max(1f, getWidth() - gap) / width;
        if (FIT_PAGE.equals(zoomMode)) return Math.min(fit, getHeight() / height);
        return MANUAL.equals(zoomMode) ? fit * clamp(zoom, 0.1f, 12f) : fit;
    }

    private float initialPagedY(float height, float ratio) {
        if (height > getHeight()) return -clamp(ratio, 0f, 1f) * (height - getHeight());
        return FIT_WIDTH.equals(zoomMode) ? 0f : (getHeight() - height) / 2f;
    }

    private void centerPagedOnRatio(float restoreRatio) {
        singleX = (getWidth() - pagedDisplayWidth(singleScale)) / 2f;
        singleY = initialPagedY(pagedDisplayHeight(singleScale), restoreRatio);
        clampSingleOffsets();
        pageRatio = currentSingleRatio();
    }

    private void applyPagedZoom(float requestedZoom, float focusX, float focusY) {
        if (pages.isEmpty()) return;
        float horizontalAnchor = (focusX - singleX) /
                Math.max(1f, pagedDisplayWidth(singleScale));
        float verticalAnchor = (focusY - singleY) /
                Math.max(1f, pagedDisplayHeight(singleScale));
        zoomMode = MANUAL;
        zoom = clamp(requestedZoom, 0.1f, 12f);
        singleScale = fitWidthScale() * zoom;
        singleX = focusX - horizontalAnchor * pagedDisplayWidth(singleScale);
        singleY = focusY - verticalAnchor * pagedDisplayHeight(singleScale);
        clampSingleOffsets();
        pageRatio = currentSingleRatio();
        notifyZoom();
        notifyPosition();
        invalidate();
    }

    private void applyContinuousZoom(float requestedZoom, float focusX, float focusY) {
        if (pages.isEmpty() || getWidth() <= 0) return;
        // Gaps and issue separators do not scale. Preserve the page and local position
        // under the gesture, rather than a fraction of the entire document height.
        int focusPage = continuousLayout.pageAt(documentScroll + focusY);
        float focusRatio = continuousLayout.pageRatio(focusPage, documentScroll + focusY);
        double focusGap = documentScroll + focusY -
                continuousLayout.positionFor(focusPage, focusRatio);
        float oldWidth = contentWidth() * continuousZoom;
        float oldLeft = (getWidth() - oldWidth) / 2f + continuousPanX;
        float horizontalAnchor = (focusX - oldLeft) / Math.max(1f, oldWidth);

        continuousZoom = clamp(requestedZoom, 0.6f, 5f);
        zoom = continuousZoom;
        zoomMode = CONTINUOUS;
        calculateContinuousLayout();
        documentScroll = clampScroll(
                continuousLayout.positionFor(focusPage, focusRatio) + focusGap - focusY);
        float newWidth = contentWidth() * continuousZoom;
        continuousPanX = focusX - horizontalAnchor * newWidth - (getWidth() - newWidth) / 2f;
        clampContinuousPan();
        updateContinuousPosition();
        notifyZoom();
        invalidate();
    }

    private void relayoutContinuousAround(int anchorPage, float anchorRatio) {
        calculateContinuousLayout();
        documentScroll = clampScroll(continuousLayout.positionFor(anchorPage, anchorRatio));
        clampContinuousPan();
        updateContinuousPosition();
    }

    private void clampSingleOffsets() {
        if (pages.isEmpty()) return;
        float width = pagedDisplayWidth(singleScale);
        float height = pagedDisplayHeight(singleScale);
        if (width <= getWidth()) singleX = (getWidth() - width) / 2f;
        else singleX = clamp(singleX, getWidth() - width, 0f);

        if (height <= getHeight()) {
            singleY = FIT_WIDTH.equals(zoomMode) ? 0f : (getHeight() - height) / 2f;
        } else {
            singleY = clamp(singleY, getHeight() - height, 0f);
        }
    }

    private void clampContinuousPan() {
        float overflow = Math.max(0f, (contentWidth() * continuousZoom - getWidth()) / 2f);
        continuousPanX = clamp(continuousPanX, -overflow, overflow);
    }

    private double clampScroll(double value) {
        return Math.max(0d, Math.min(value, continuousLayout.maximumScroll(getHeight())));
    }

    private float currentSingleRatio() {
        if (pages.isEmpty()) return 0f;
        float height = pagedDisplayHeight(singleScale);
        float range = height - getHeight();
        return range <= 0f ? 0f : clamp(-singleY / range, 0f, 1f);
    }

    private void updateContinuousPosition() {
        if (continuousLayout.size() == 0) return;
        int newPage = continuousLayout.pageAt(documentScroll + 1f);
        float newRatio = continuousLayout.pageRatio(newPage, documentScroll);
        page = newPage;
        pageRatio = newRatio;
        notifyPosition();
        notifyContinuousBoundaries();
    }

    private float fitWidthScale() {
        if (pages.isEmpty()) return 1f;
        float available = Math.max(1f, getWidth() - pagedScreenGap());
        return available / pagedSourceWidth();
    }

    private float pagedSourceWidth() {
        if (splitCrop != null) return splitCrop.width();
        if (!spread || spreadLayout.endFor(page) == page) return pages.get(page).width;
        float height = pagedSourceHeight();
        return normalizedPageWidth(spreadLayout.leftPage(page, rightToLeft), height) +
                normalizedPageWidth(spreadLayout.rightPage(page, rightToLeft), height);
    }

    private float pagedSourceHeight() {
        if (!spread || spreadLayout.endFor(page) == page) return pages.get(page).height;
        return Math.max(pages.get(spreadLayout.leftPage(page, rightToLeft)).height,
                pages.get(spreadLayout.rightPage(page, rightToLeft)).height);
    }

    private float pagedDisplayWidth(float scale) {
        return pagedSourceWidth() * scale + pagedScreenGap();
    }

    private float pagedDisplayHeight(float scale) {
        return pagedSourceHeight() * scale;
    }

    private float pagedScreenGap() {
        return spread && spreadLayout.endFor(page) > page ? pageGap : 0f;
    }

    private float normalizedPageWidth(int pageIndex, float commonHeight) {
        PageInfo info = pages.get(pageIndex);
        return commonHeight * info.width / info.height;
    }

    private float contentWidth() {
        return Math.max(1f, getWidth() - pageGap * 2f);
    }

    private void installContinuousDocuments(List<ContinuousDocument> documents) {
        ArrayList<ContinuousDocument> accepted = new ArrayList<>();
        int pageCount = 0;
        for (ContinuousDocument document : documents) {
            if (document == null || document.renderer == null || document.pages == null ||
                    document.pages.isEmpty()) continue;
            accepted.add(document);
            pageCount += document.pages.size();
        }
        if (accepted.isEmpty()) return;

        continuousDocuments = Collections.unmodifiableList(accepted);
        ArrayList<ContinuousPageMap.Issue> issues = new ArrayList<>();
        ArrayList<PageInfo> flattened = new ArrayList<>(pageCount);
        for (ContinuousDocument document : accepted) {
            issues.add(new ContinuousPageMap.Issue(document.key, document.pages.size()));
            flattened.addAll(document.pages);
        }
        pageMap = new ContinuousPageMap(issues);
        continuousExtraBefore = new float[pageMap.size()];
        for (int issue = 1; issue < pageMap.issueCount(); issue++) {
            continuousExtraBefore[pageMap.start(issue)] = issueSeparatorHeight;
        }
        continuousSnapshot = flattened;
        pages = Collections.unmodifiableList(flattened);
        topApproachSent = false;
        bottomApproachSent = false;
    }

    private void clearContinuousDocuments() {
        continuousSnapshot = Collections.emptyList();
        continuousDocuments = Collections.emptyList();
        pageMap = new ContinuousPageMap(Collections.emptyList());
        continuousExtraBefore = new float[0];
        topBoundaryText = "";
        bottomBoundaryText = "";
        topBoundaryRetry = false;
        bottomBoundaryRetry = false;
        topApproachSent = false;
        bottomApproachSent = false;
    }

    private int issueFor(int globalPage) {
        return continuous ? pageMap.issueFor(globalPage) : -1;
    }

    private int localPageFor(int globalPage) {
        return continuous ? pageMap.localPageFor(globalPage)
                : clamp(globalPage, 0, Math.max(0, pages.size() - 1));
    }

    private int globalPageFor(String key, int localPage) {
        return pageMap.globalPageFor(key, localPage, page);
    }

    private TileRenderer rendererForPage(int globalPage) {
        int issue = issueFor(globalPage);
        return issue >= 0 && issue < continuousDocuments.size()
                ? continuousDocuments.get(issue).renderer : renderer;
    }

    private void calculateContinuousLayout() {
        if (continuousExtraBefore.length > 0) {
            continuousExtraBefore[0] = boundaryHeight;
        }
        continuousLayout.calculate(
                pages, contentWidth(), continuousZoom, pageGap,
                continuousExtraBefore,
                boundaryHeight);
    }

    private void drawContinuousLabels(Canvas canvas, int first, int last) {
        for (int issue = 1; issue < pageMap.issueCount(); issue++) {
            int start = pageMap.start(issue);
            if (start < first - 1 || start > last + 1) continue;
            float center = (float) (continuousLayout.top(start) - issueSeparatorHeight / 2f - documentScroll);
            drawSeparatorLabel(canvas, continuousDocuments.get(issue).title, center);
        }
        if (!topBoundaryText.isEmpty() && pageMap.issueCount() > 0) {
            float center = (float) (continuousLayout.top(0) - boundaryHeight / 2f - documentScroll);
            if (center > -boundaryHeight && center < getHeight() + boundaryHeight) {
                drawSeparatorLabel(canvas, topBoundaryText, center);
            }
        }
        if (!bottomBoundaryText.isEmpty() && continuousLayout.size() > 0) {
            float center = (float) (continuousLayout.documentHeight() - boundaryHeight / 2f - documentScroll);
            if (center > -boundaryHeight && center < getHeight() + boundaryHeight) {
                drawSeparatorLabel(canvas, bottomBoundaryText, center);
            }
        }
    }

    private void drawSeparatorLabel(Canvas canvas, String text, float centerY) {
        float inset = Ui.dp(getContext(), 22);
        canvas.drawLine(inset, centerY - Ui.dp(getContext(), 17),
                getWidth() - inset, centerY - Ui.dp(getContext(), 17), separatorLinePaint);
        String fitted = text == null ? "" : text;
        float maximum = Math.max(1f, getWidth() - Ui.dp(getContext(), 32));
        while (fitted.length() > 1 && separatorPaint.measureText(fitted) > maximum) {
            fitted = fitted.substring(0, fitted.length() - 1);
        }
        if (!fitted.equals(text)) fitted = fitted.trim() + "…";
        canvas.drawText(fitted, getWidth() / 2f,
                centerY + Ui.dp(getContext(), 7), separatorPaint);
    }

    private void notifyContinuousBoundaries() {
        if (listener == null || !continuous || continuousLayout.size() == 0) return;
        float threshold = Math.max(getHeight() * 1.5f, Ui.dp(getContext(), 480));
        double maximum = continuousLayout.maximumScroll(getHeight());
        if (documentScroll <= threshold && !topApproachSent) {
            topApproachSent = true;
            listener.onContinuousBoundaryApproached(-1);
        } else if (documentScroll > threshold * 1.5f) {
            topApproachSent = false;
        }
        if (maximum - documentScroll <= threshold && !bottomApproachSent) {
            bottomApproachSent = true;
            listener.onContinuousBoundaryApproached(1);
        } else if (maximum - documentScroll > threshold * 1.5f) {
            bottomApproachSent = false;
        }
    }

    private void showGlobalPage(int targetPage, float restoreRatio) {
        page = clamp(targetPage, 0, pages.size() - 1);
        pageRatio = clamp(restoreRatio, 0f, 1f);
        scroller.forceFinished(true);
        documentScroll = clampScroll(continuousLayout.positionFor(page, pageRatio));
        updateContinuousPosition();
        invalidate();
    }

    private void showContinuousIssueEnd(int issue) {
        if (issue < 0 || issue >= pageMap.issueCount()) return;
        int end = pageMap.end(issue);
        double bottom = continuousLayout.top(end) + continuousLayout.height(end) + pageGap;
        scroller.forceFinished(true);
        documentScroll = clampScroll(Math.max(
                continuousLayout.top(pageMap.start(issue)),
                bottom - Math.max(1, getHeight())));
        updateContinuousPosition();
        invalidate();
    }

    private void notifyPosition() {
        if (listener == null || pages.isEmpty()) return;
        listener.onReaderPositionChanged(
                continuous ? continuousDocumentKey() : "", page(), pageRatio);
    }

    private void notifyUserScrolledForward(String previousKey, boolean forward) {
        if (!forward || listener == null) return;
        String currentKey = continuousDocumentKey();
        if (!previousKey.isEmpty() && !previousKey.equals(currentKey)) {
            listener.onContinuousIssueCrossedByScroll(previousKey, currentKey);
        }
        if (!currentKey.isEmpty() && isAtDocumentEnd()) {
            listener.onContinuousReadingCompleted(currentKey);
        }
    }

    private void notifyZoom() {
        if (listener != null) listener.onReaderZoomChanged(zoomMode(), zoom());
    }

    private final class Gestures extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(MotionEvent event) {
            scroller.forceFinished(true);
            forwardFling = false;
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent first, MotionEvent current, float distanceX, float distanceY) {
            if (zoomGestureGate.isScaling()) return true;
            if (continuous) {
                String previousKey = continuousDocumentKey();
                double previousScroll = documentScroll;
                documentScroll = clampScroll(documentScroll + distanceY);
                continuousPanX -= distanceX;
                clampContinuousPan();
                updateContinuousPosition();
                notifyUserScrolledForward(previousKey, distanceY > 0f &&
                        documentScroll >= previousScroll);
            } else {
                singleX -= distanceX;
                singleY -= distanceY;
                clampSingleOffsets();
                pageRatio = currentSingleRatio();
                notifyPosition();
            }
            invalidate();
            return true;
        }

        @Override
        public boolean onFling(MotionEvent first, MotionEvent last, float velocityX, float velocityY) {
            if (zoomGestureGate.hasConsumedScale()) return true;
            if (!continuous && Math.abs(velocityX) > Ui.dp(getContext(), 700) &&
                    Math.abs(velocityX) > Math.abs(velocityY) * 1.35f &&
                    singleScale <= fitWidthScale() * 1.08f) {
                int physical = velocityX < 0 ? 1 : -1;
                int logical = rightToLeft ? -physical : physical;
                if (listener != null) listener.onNavigateRequested(logical);
                return true;
            }

            if (continuous) {
                forwardFling = velocityY < 0f;
                // OverScroller uses integer coordinates. Fling relative to the current anchor
                // so even a document taller than Integer.MAX_VALUE remains scrollable.
                flingStartScroll = documentScroll;
                int minimum = (int) -Math.min(Integer.MAX_VALUE, documentScroll);
                int maximum = (int) Math.min(Integer.MAX_VALUE,
                        continuousLayout.maximumScroll(getHeight()) - documentScroll);
                scroller.fling(0, 0, 0, Math.round(-velocityY),
                        0, 0, minimum, maximum);
            } else {
                int maximumX = Math.round(Math.max(
                        0f, pagedDisplayWidth(singleScale) - getWidth()));
                int maximumY = Math.round(Math.max(
                        0f, pagedDisplayHeight(singleScale) - getHeight()));
                scroller.fling(Math.round(-singleX), Math.round(-singleY),
                        Math.round(-velocityX), Math.round(-velocityY),
                        0, maximumX, 0, maximumY);
            }
            postInvalidateOnAnimation();
            return true;
        }

        @Override
        public boolean onSingleTapConfirmed(MotionEvent event) {
            performClick();
            if (!pages.isEmpty()) {
                int hitPage = continuous
                        ? continuousLayout.pageAt(documentScroll + event.getY()) : page;
                TileRenderer hitRenderer = continuous ? rendererForPage(hitPage) : renderer;
                if (hitRenderer != null && hitRenderer.isUnavailable()) {
                    float scale = continuous ? contentWidth() * continuousZoom / 1000f : singleScale;
                    float left = continuous
                            ? (getWidth() - contentWidth() * continuousZoom) / 2f + continuousPanX
                            : singleX;
                    float top = continuous ? (float) (continuousLayout.top(hitPage) - documentScroll) : singleY;
                    if (TileRenderer.hitsNoticeRetry(
                            (event.getX() - left) / scale, (event.getY() - top) / scale)) {
                        if (listener != null) listener.onUnavailableRetry(hitRenderer.documentKey());
                        return true;
                    }
                }
            }
            if (continuous && continuousLayout.size() > 0) {
                double documentY = documentScroll + event.getY();
                if (topBoundaryRetry && documentY < continuousLayout.top(0)) {
                    if (listener != null) listener.onContinuousBoundaryRetry(-1);
                    return true;
                }
                if (bottomBoundaryRetry &&
                        documentY > continuousLayout.documentHeight() - boundaryHeight) {
                    if (listener != null) listener.onContinuousBoundaryRetry(1);
                    return true;
                }
            }
            if (!continuous && tapZones && getWidth() > 0) {
                float fraction = event.getX() / getWidth();
                if (fraction < 0.24f || fraction > 0.76f) {
                    int physical = fraction > 0.5f ? 1 : -1;
                    int logical = rightToLeft ? -physical : physical;
                    if (listener != null) listener.onNavigateRequested(logical);
                    return true;
                }
            }
            if (listener != null) listener.onChromeToggleRequested();
            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent event) {
            if (zoomGestureGate.isLocked()) return true;
            if (continuous) {
                float target = continuousZoom > 1.08f ? 1f : 2f;
                applyContinuousZoom(target, event.getX(), event.getY());
            } else if (MANUAL.equals(zoomMode) && zoom > 1.08f) {
                fitWidth();
            } else {
                applyPagedZoom(2.25f, event.getX(), event.getY());
            }
            return true;
        }
    }

    private final class Scaling extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        @Override
        public boolean onScaleBegin(ScaleGestureDetector detector) {
            zoomGestureGate.begin(detector.getCurrentSpan());
            pinchStartZoom = continuous
                    ? continuousZoom
                    : (MANUAL.equals(zoomMode)
                            ? zoom
                            : singleScale / Math.max(0.0001f, fitWidthScale()));
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            float gestureScale = zoomGestureGate.scaleFor(detector.getCurrentSpan());
            if (!zoomGestureGate.isScaling()) return true;
            if (continuous) {
                applyContinuousZoom(
                        pinchStartZoom * gestureScale, detector.getFocusX(), detector.getFocusY());
            } else {
                applyPagedZoom(
                        pinchStartZoom * gestureScale, detector.getFocusX(), detector.getFocusY());
            }
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector detector) {
            zoomGestureGate.end();
        }
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static float clamp(float value, float minimum, float maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
