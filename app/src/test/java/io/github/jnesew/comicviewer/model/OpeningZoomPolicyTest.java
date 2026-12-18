package io.github.jnesew.comicviewer.model;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class OpeningZoomPolicyTest {
    @Test
    public void seriesFitAppliesUntilAnIssueHasRememberedZoom() {
        ReadingProgress issue = new ReadingProgress();
        issue.seriesId = 4;
        issue.seriesZoom = "fit_page";
        issue.read = true; // Marking read without opening does not create remembered zoom.
        assertEquals("fit_page", OpeningZoomPolicy.resolve(issue, true, "fit_width").mode());
        issue.lastOpened = 23L;
        issue.zoomMode = "manual";
        issue.zoom = 2.25f;
        OpeningZoomPolicy.OpeningZoom remembered = OpeningZoomPolicy.resolve(issue, true, "fit_width");
        assertEquals("manual", remembered.mode());
        assertEquals(2.25f, remembered.zoom(), 0.0001f);
        assertEquals("fit_page", OpeningZoomPolicy.resolve(issue, false, "fit_width").mode());
        issue.seriesZoom = "fit_width";
        assertEquals("fit_width", OpeningZoomPolicy.resolve(issue, false, "fit_page").mode());
        issue.seriesZoom = "manual";
        assertEquals("fit_page", OpeningZoomPolicy.resolve(issue, false, "fit_page").mode());
        issue.seriesId = 0;
        issue.seriesZoom = "fit_width";
        assertEquals("fit_page", OpeningZoomPolicy.resolve(issue, false, "fit_page").mode());
    }

    @Test
    public void fallsBackToGlobalThenFitWidthForMissingOrInvalidSettings() {
        ReadingProgress issue = new ReadingProgress();
        assertEquals("fit_page", OpeningZoomPolicy.resolve(issue, true, "fit_page").mode());
        assertEquals("fit_width", OpeningZoomPolicy.resolve(issue, true, "").mode());
        issue.lastOpened = 1L;
        issue.zoomMode = "manual";
        issue.zoom = Float.NaN;
        assertEquals("fit_page", OpeningZoomPolicy.resolve(issue, true, "fit_page").mode());
        issue.zoomMode = "unexpected";
        issue.zoom = 3f;
        OpeningZoomPolicy.OpeningZoom result = OpeningZoomPolicy.resolve(issue, true, "unexpected");
        assertEquals("fit_width", result.mode());
        assertEquals(1f, result.zoom(), 0.0001f);
        assertEquals(OpeningZoomPolicy.APP_DEFAULT, OpeningZoomPolicy.normalizeGlobalDefault("unexpected"));
    }

    @Test
    public void rememberedContinuousZoomIsPreserved() {
        ReadingProgress issue = new ReadingProgress();
        issue.lastOpened = 1L;
        issue.zoomMode = "continuous";
        issue.zoom = 1.6f;
        OpeningZoomPolicy.OpeningZoom result = OpeningZoomPolicy.resolve(issue, true, "fit_page");

        assertEquals("continuous", result.mode());
        assertEquals(1.6f, result.zoom(), 0.0001f);
    }
}
