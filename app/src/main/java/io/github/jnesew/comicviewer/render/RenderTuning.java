package io.github.jnesew.comicviewer.render;

/** Reader policy and explicit benchmark controls. BASELINE preserves the live-tested old policy. */
public final class RenderTuning {
    public static final RenderTuning BASELINE = new RenderTuning(false, false, false, false, 0);
    public static final RenderTuning READER = reader(0);
    public final boolean byteLookahead;
    public final boolean refill;
    public final boolean predictedFrame;
    public final boolean historyFallback;
    public final int cacheMiB;
    private final boolean admissionOnly;
    public final boolean prioritized;
    public enum TurnExperiment { NONE, KEEP_NEIGHBORS, PREDICT_AT_START }
    final TurnExperiment turnExperiment;
    public enum Experiment { NONE, CONTROL, CONTINUITY, COVERAGE, RETENTION, BOUNDARY, TRANSITION }
    public final Experiment experiment;

    public RenderTuning(boolean byteLookahead, boolean refill, boolean predictedFrame,
            boolean historyFallback, int cacheMiB) {
        this(byteLookahead, refill, predictedFrame, historyFallback, cacheMiB, false);
    }

    /** Independent diagnostic control for admission without extending range or enabling refill. */
    public RenderTuning(boolean byteLookahead, boolean refill, boolean predictedFrame,
            boolean historyFallback, int cacheMiB, boolean admissionOnly) {
        this(byteLookahead, refill, predictedFrame, historyFallback, cacheMiB, admissionOnly, false, TurnExperiment.NONE, Experiment.NONE);
    }

    private RenderTuning(boolean byteLookahead, boolean refill, boolean predictedFrame,
            boolean historyFallback, int cacheMiB, boolean admissionOnly, boolean prioritized,
            TurnExperiment turnExperiment, Experiment experiment) {
        this.byteLookahead = byteLookahead;
        this.refill = refill;
        this.predictedFrame = predictedFrame;
        this.historyFallback = historyFallback;
        this.cacheMiB = Math.max(0, Math.min(128, cacheMiB));
        this.admissionOnly = admissionOnly;
        this.prioritized = prioritized;
        this.turnExperiment = turnExperiment;
        this.experiment = experiment;
    }

    /** Larger capacity remains an explicit comparison choice until live validation. */
    public static RenderTuning reader(int requestedMiB) {
        return reader(requestedMiB, TurnExperiment.NONE);
    }

    /** Single-page diagnostic controls use the ordinary reader's memory allowance. */
    public static RenderTuning turnProbe(TurnExperiment experiment) {
        return reader(0, experiment);
    }

    private static RenderTuning reader(int requestedMiB, TurnExperiment experiment) {
        return reader(requestedMiB, experiment, Experiment.NONE);
    }

    /** Isolated alternatives to the pre-rollout reader. Cannot combine with turn probes. */
    public static RenderTuning experiment(Experiment experiment) {
        return reader(0, TurnExperiment.NONE, experiment);
    }

    private static RenderTuning reader(int requestedMiB, TurnExperiment turn, Experiment experiment) {
        return new RenderTuning(false, true, true, false,
                Math.max(0, Math.min(64, requestedMiB)), true, true, turn, experiment);
    }

    /** CONTROL keeps the pre-rollout benchmark reference independent of reader defaults. */
    boolean continuesPrefetch(boolean tallRaster) {
        return experiment == Experiment.CONTINUITY || experiment == Experiment.BOUNDARY ||
                (prioritized && experiment == Experiment.NONE && tallRaster);
    }

    /** Only optional replacement honors the first neighbor skipped in a jump chain. */
    int skippedPage(int previous, int from, int to) {
        if (!prioritized || (experiment != Experiment.NONE && experiment != Experiment.RETENTION)) return -1;
        if (from == to) return previous;
        if (Math.abs(to - from) == 1) return -1;
        return previous >= 0 ? previous : from + Integer.signum(to - from);
    }

    public boolean boundedAdmission() { return admissionOnly || byteLookahead || refill || cacheMiB > 0; }

    /** Separate from the requested capacity: Java/native/system checks still gate work. */
    public long cacheBytes(long heap, String level) {
        if (BufferingPolicy.STANDARD.equals(BufferingPolicy.normalize(level))) return 0;
        if (prioritized && cacheMiB > 0) {
            if (!BufferingPolicy.HIGH.equals(BufferingPolicy.normalize(level))) {
                return BufferingPolicy.speculativeBytes(level, heap);
            }
            return Math.min(cacheMiB * 1024L * 1024L, Math.max(0L, heap / 4L));
        }
        return cacheMiB == 0 ? BufferingPolicy.speculativeBytes(level, heap)
                : Math.min(cacheMiB * 1024L * 1024L, Math.max(0L, heap / 2L));
    }
}
