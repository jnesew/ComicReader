package io.github.jnesew.comicviewer.model;

public final class OpeningZoomPolicy {
    public static final String APP_DEFAULT = "";
    public static final String FIT_WIDTH = "fit_width";
    public static final String FIT_PAGE = "fit_page";

    private static final String MANUAL = "manual";
    private static final String CONTINUOUS = "continuous";

    private OpeningZoomPolicy() {
    }

    public static String normalizeGlobalDefault(String value) {
        if (FIT_WIDTH.equals(value) || FIT_PAGE.equals(value)) return value;
        return APP_DEFAULT;
    }

    public static String defaultMode(ReadingProgress issue, String globalDefault) {
        String series = issue.seriesId > 0 ? normalizeGlobalDefault(issue.seriesZoom) : APP_DEFAULT;
        if (!series.isEmpty()) return series;
        return FIT_PAGE.equals(globalDefault) ? FIT_PAGE : FIT_WIDTH;
    }

    public static OpeningZoom resolve(ReadingProgress issue, boolean rememberPerTitle, String globalDefault) {
        if (rememberPerTitle && issue.lastOpened > 0 && isRememberedMode(issue.zoomMode)
                && Float.isFinite(issue.zoom) && issue.zoom > 0f) {
            return new OpeningZoom(issue.zoomMode, issue.zoom);
        }
        return new OpeningZoom(defaultMode(issue, globalDefault), 1f);
    }

    private static boolean isRememberedMode(String mode) {
        return FIT_WIDTH.equals(mode) || FIT_PAGE.equals(mode) ||
                MANUAL.equals(mode) || CONTINUOUS.equals(mode);
    }

    public static final class OpeningZoom {
        private final String mode;
        private final float zoom;

        private OpeningZoom(String mode, float zoom) {
            this.mode = mode;
            this.zoom = zoom;
        }

        public String mode() {
            return mode;
        }

        public float zoom() {
            return zoom;
        }
    }
}
