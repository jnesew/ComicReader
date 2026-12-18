package io.github.jnesew.comicviewer.render;

/** Optional bounded counters. No logging, identifiers, or per-event allocations in hot paths. */
public final class RenderMetrics {
    final RenderTrace trace;

    public RenderMetrics() { this(null); }
    RenderMetrics(RenderTrace trace) { this.trace = trace; }

    private long draws, decoded, speculativeDecoded, stale, failures, admissionsDenied;
    private long coarseDecoded, coarseQueueNanos, speculativeQueueNanos, prefetchDemanded;
    private long decodeNanos, queueNanos, extractedNanos, usefulBytes, evictedBytes;
    private long peakVisible, peakBacking, peakShared, peakPending, peakSharedPending;
    private long peakVisiblePending, peakPixels;
    private long planningNanos, planningCalls, guardNanos, guardCalls;
    private long growthRefusals, nativeRefusals, pressureRefusals, guardTrimmedBytes, guardTrims;
    private long capacityDenials, memoryDenials, guardRefusals;
    private long priorityEvicted, nearDenied, publications, publishedBytes, largestPublication;
    private long repeatPrefetchSkips;
    private long boundaryHolds, continuedPrefetches, deferredRefinements, protectedCandidates;

    synchronized void boundaryHold() { if (collecting) boundaryHolds++; }
    synchronized void continuedPrefetch() { if (collecting) continuedPrefetches++; }
    synchronized void deferredRefinement() { if (collecting) deferredRefinements++; }
    synchronized void protectedCandidate() { if (collecting) protectedCandidates++; }
    private long pageExtractions, decoderOpens, decoderEvictions, decoderDenials;
    private double frameArea, frameMissing, lastMissing, missingAreaNanos;
    private double frameUncovered, lastUncovered, uncoveredAreaNanos;
    private long uncoveredFrames;
    private long completedDraw;
    private long lastFrameTime;
    private boolean collecting;

    public synchronized void start(long now) { collecting = true; lastFrameTime = now; lastMissing = lastUncovered = 1; }
    public synchronized long draws() { return draws; }
    public synchronized void beginFrame(long now) {
        if (!collecting) return;
        integrate(now);
        frameArea = frameMissing = frameUncovered = 0;
        draws++;
    }
    public synchronized void area(double area, boolean missing) {
        area(area, missing, missing ? area : 0);
    }
    /** Uncovered means no exact tile or cached fallback, irrespective of the comic's pixel colors. */
    public synchronized void area(double area, boolean missing, double uncoveredArea) {
        if (!collecting) return;
        frameArea += area;
        if (missing) frameMissing += area;
        if (missing) frameUncovered += Math.max(0, Math.min(area, uncoveredArea));
    }
    public synchronized void endFrame() {
        if (collecting) {
            lastMissing = frameArea == 0 ? 0 : Math.min(1, frameMissing / frameArea);
            lastUncovered = frameArea == 0 ? 0 : Math.min(lastMissing, frameUncovered / frameArea);
            if (trace != null) trace.frame(frameArea, lastMissing, lastUncovered);
            completedDraw = draws;
            if (lastUncovered > .00001) uncoveredFrames++;
        }
    }
    private void integrate(long now) {
        now = Math.max(lastFrameTime, now);
        if (lastFrameTime > 0) {
            missingAreaNanos += Math.max(0, now - lastFrameTime) * lastMissing;
            uncoveredAreaNanos += Math.max(0, now - lastFrameTime) * lastUncovered;
        }
        lastFrameTime = now;
    }
    synchronized boolean frameHasGap() { return collecting && frameUncovered > 0; }
    public synchronized double missingFraction() { return lastMissing; }
    public synchronized boolean hasExactFrameAfter(long draw) {
        return completedDraw > draw && lastMissing < .00001;
    }
    public synchronized double uncoveredFraction() { return lastUncovered; }
    synchronized void prefetchDemanded() { if (collecting) prefetchDemanded++; }
    public synchronized void decode(boolean speculative, boolean coarse, long duration, long queued) {
        if (!collecting) return;
        decoded++;
        if (speculative) {
            speculativeDecoded++;
            speculativeQueueNanos += queued;
        } else if (coarse) {
            coarseDecoded++;
            coarseQueueNanos += queued;
        }
        decodeNanos += duration; queueNanos += queued;
    }
    public synchronized void extracted(long nanos) { if (collecting) { extractedNanos += nanos; pageExtractions++; } }
    public synchronized void decoderOpened() { if (collecting) decoderOpens++; }
    public synchronized void decoderEvicted() { if (collecting) decoderEvictions++; }
    public synchronized void decoderDenied() { if (collecting) decoderDenials++; }
    public synchronized void stale() { if (collecting) stale++; }
    public synchronized void failure() { if (collecting) failures++; }
    public synchronized void denied() { if (collecting) admissionsDenied++; }
    public synchronized void capacityDenied() { if (collecting) { admissionsDenied++; capacityDenials++; } }
    public synchronized void memoryDenied() { if (collecting) { admissionsDenied++; memoryDenials++; } }
    synchronized void guardRefused(long headroom, long trimmedBytes) {
        if (!collecting) return;
        guardRefusals++;
        if (headroom == BufferingPolicy.PRESSURE) pressureRefusals++;
        else if (headroom < 0) nativeRefusals++;
        else growthRefusals++;
        guardTrimmedBytes += trimmedBytes;
        if (trimmedBytes > 0) guardTrims++;
    }
    public synchronized void planning(long nanos) { if (collecting) { planningCalls++; planningNanos += Math.max(0, nanos); } }
    public synchronized void guard(long nanos) { if (collecting) { guardCalls++; guardNanos += Math.max(0, nanos); } }
    public synchronized void useful(long bytes) { if (collecting) usefulBytes += bytes; }
    public synchronized void evicted(long bytes) { if (collecting) evictedBytes += bytes; }
    public synchronized void priorityEvicted(long bytes) { if (collecting) priorityEvicted += bytes; }
    public synchronized void nearDenied() { if (collecting) nearDenied++; }
    public synchronized void repeatPrefetchSkipped() { if (collecting) repeatPrefetchSkips++; }
    public synchronized void published(long bytes) {
        if (!collecting) return;
        publications++; publishedBytes += bytes;
        largestPublication = Math.max(largestPublication, bytes);
    }
    public synchronized void memory(long visible, long backing, long shared, long pending) {
        memory(visible, backing, shared, pending, 0);
    }
    public synchronized void memory(long visible, long backing, long shared, long pending, long visiblePending) {
        if (!collecting) return;
        peakVisible = Math.max(peakVisible, visible); peakBacking = Math.max(peakBacking, backing);
        peakShared = Math.max(peakShared, shared); peakPending = Math.max(peakPending, pending);
        peakSharedPending = Math.max(peakSharedPending, shared + pending);
        peakVisiblePending = Math.max(peakVisiblePending, visiblePending);
        peakPixels = Math.max(peakPixels, visible + backing + shared + pending + visiblePending);
    }
    /** Fixed schema, usable without Android JSON in policy tests. */
    public synchronized java.util.Map<String, Number> finish(long now) {
        java.util.Map<String, Number> result = snapshot(now);
        collecting = false;
        return result;
    }
    /** Non-destructive diagnostic checkpoint; counters continue through a sustained session. */
    public synchronized java.util.Map<String, Number> snapshot(long now) {
        if (collecting) integrate(now);
        java.util.Map<String, Number> result = new java.util.LinkedHashMap<>();
        result.put("draws", draws); result.put("decoded_tiles", decoded);
        result.put("speculative_decoded_tiles", speculativeDecoded);
        result.put("coarse_decoded_tiles", coarseDecoded);
        result.put("detail_decoded_tiles", decoded - coarseDecoded - speculativeDecoded);
        result.put("speculative_queue_ms", speculativeQueueNanos / 1e6);
        result.put("coarse_queue_ms", coarseQueueNanos / 1e6);
        result.put("detail_queue_ms", (queueNanos - coarseQueueNanos - speculativeQueueNanos) / 1e6);
        result.put("pending_prefetch_demanded", prefetchDemanded);
        result.put("decode_ms", decodeNanos / 1e6); result.put("queue_ms", queueNanos / 1e6);
        result.put("extract_ms", extractedNanos / 1e6);
        result.put("page_extractions", pageExtractions);
        result.put("decoder_opens", decoderOpens);
        result.put("decoder_evictions", decoderEvictions);
        result.put("decoder_denials", decoderDenials);
        result.put("exact_missing_area_ms", missingAreaNanos / 1e6);
        result.put("uncovered_area_ms", uncoveredAreaNanos / 1e6);
        result.put("uncovered_frames", uncoveredFrames);
        result.put("fallback_area_ms", Math.max(0, missingAreaNanos - uncoveredAreaNanos) / 1e6);
        result.put("stale_results", stale); result.put("render_failures", failures);
        result.put("admission_denials", admissionsDenied);
        result.put("prefetched_bytes_used", usefulBytes); result.put("unused_prefetch_evicted_bytes", evictedBytes);
        result.put("peak_visible_bytes", peakVisible); result.put("peak_backing_bytes", peakBacking);
        result.put("peak_shared_bytes", peakShared); result.put("peak_pending_bytes", peakPending);
        result.put("peak_shared_plus_pending_bytes", peakSharedPending);
        result.put("peak_visible_pending_bytes", peakVisiblePending);
        result.put("peak_session_pixel_bytes", peakPixels);
        result.put("planning_calls", planningCalls); result.put("planning_ms", planningNanos / 1e6);
        result.put("guard_checks", guardCalls); result.put("guard_check_ms", guardNanos / 1e6);
        result.put("capacity_denials", capacityDenials); result.put("memory_denials", memoryDenials);
        result.put("guard_refusals", guardRefusals);
        result.put("growth_refusals", growthRefusals);
        result.put("native_refusals", nativeRefusals);
        result.put("pressure_refusals", pressureRefusals);
        result.put("guard_trims", guardTrims);
        result.put("guard_trimmed_bytes", guardTrimmedBytes);
        result.put("priority_replaced_bytes", priorityEvicted);
        result.put("near_admission_denials", nearDenied);
        result.put("repeat_prefetch_skips", repeatPrefetchSkips);
        result.put("boundary_holds", boundaryHolds);
        result.put("continued_prefetches", continuedPrefetches);
        result.put("deferred_refinements", deferredRefinements);
        result.put("protected_candidates", protectedCandidates);
        result.put("tile_publications", publications);
        result.put("published_tile_bytes", publishedBytes);
        result.put("peak_published_tile_bytes", largestPublication);
        return result;
    }
}
