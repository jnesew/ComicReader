package io.github.jnesew.comicviewer.data;

import android.app.Activity;
import android.app.Instrumentation;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.util.Log;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.render.RenderCoordinator;
import io.github.jnesew.comicviewer.render.BufferingPolicy;
import io.github.jnesew.comicviewer.render.TileKey;
import io.github.jnesew.comicviewer.render.RasterRenderingTests;
import io.github.jnesew.comicviewer.render.ReaderGeometryTests;
import io.github.jnesew.comicviewer.render.FormatRenderingTests;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Platform-only instrumentation: exercises the production helper and real Android SQLite. */
public final class DatabaseTestRunner extends Instrumentation {
    private static final String NAME = "refactor-instrumentation.sqlite3";
    private LibraryDatabase db;
    private int current;
    private int failed;
    private static final int TOTAL = 118;

    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }

    @Override public void onStart() {
        run("readingStateBackupJsonRoundTripAndValidation",
                io.github.jnesew.comicviewer.data.backup.ReadingStateBackupJsonTests::roundTripAndMalformedInputs);
        run("readingStateBackupJsonByteLimit",
                io.github.jnesew.comicviewer.data.backup.ReadingStateBackupJsonTests::byteLimit);
        run("readingStateBackupExportAndMerge", () -> ReadingStateBackupStoreTests.exportAndMerge(db));
        run("readingStateBackupAmbiguityAndRollback", () -> ReadingStateBackupStoreTests.ambiguityAndRollback(db));
        run("readingStateBackupFreshGrantedDocumentBytes",
                () -> ReadingStateBackupStoreTests.freshBytesFromGrantedDocument(this, db));
        run("readingStateBackupRejectsNewUnverifiedCandidate",
                () -> ReadingStateBackupStoreTests.rejectsNewUnverifiedCandidate(db));
        run("readingStateBackupProtectsExportAliases",
                () -> ReadingStateBackupStoreTests.protectsExportAliases(this, db));
        run("readingStateBackupImportWithoutOpening",
                () -> ReadingStateBackupStoreTests.importWithoutOpeningAllowsPositionRestore(this, db));
        run("imageFolderManagementRescansAndRejectsStaleResults", () -> ImageFolderManagementTests.refresh(this, db));
        run("readerDetailsFollowActiveIssue", () -> io.github.jnesew.comicviewer.reader.ReaderDetailsTests.activeIssue(this, db));
        run("cancelledAdjacentLoadRollsBackMetadata",
                () -> io.github.jnesew.comicviewer.reader.AdjacentPublicationTests.cancelledLoad(db));
        run("publicationMetadataRoundTrip", () -> PublicationMetadataTests.roundTrip(db));
        run("publicationMetadataFollowsReconciledSource", () -> PublicationMetadataTests.reconciliation(db));
        run("schemaTwelveAddsPublicationCacheWithoutDataLoss", () -> PublicationMetadataTests.upgradeTwelve(this));
        run("seriesOverviewDescriptionMatchesContinue", () -> io.github.jnesew.comicviewer.ui.SeriesDetailsTests.overviewAndContinue(this, db));
        run("seriesOverviewScrollAndRestore", () -> io.github.jnesew.comicviewer.ui.SeriesDetailsTests.scrollingAndRestoration(this, db));
        run("seriesOverviewHandlesMissingMetadataAndFilters", () -> io.github.jnesew.comicviewer.ui.SeriesDetailsTests.missingMetadataAndEmptyFilter(this, db));
        run("volumeViewportScrolling", () -> ReaderGeometryTests.viewportKeyScrolling(this));
        run("imageFolderDocumentsAndSavedIdentity", () -> ImageFolderTests.run(this, db));
        run("localizedActualSizeLabels", () -> ReaderGeometryTests.actualSizeLabels(this));
        run("rasterCoverFormatsAndTopCrop", () -> CoverStoreTests.rasterCovers(this));
        run("coverRollbackPreservesBytes", () -> new LibraryFeatureTests(this, db).coverRollbackPreservesBytes());
        run("coverBackfillDoesNotUndoForget", () -> new LibraryFeatureTests(this, db).coverBackfillDoesNotUndoForget());
        run("gifLibraryImportRetainsCover", () -> CoverStoreTests.gifImport(this, db));
        run("oversizedCoverRejectedAndCleanedUp", () -> CoverStoreTests.oversizedCover(this));
        run("zoomButtonsStartAtFitPageScale", () -> ReaderGeometryTests.zoomFromFitPage(this));
        run("actualSizeSurvivesRelayout", () -> ReaderGeometryTests.actualSizeRestoresConsistently(this));
        run("continuousZoomPreservesFocus", () -> ReaderGeometryTests.continuousZoomKeepsFocus(this));
        run("mixedRasterFormatsKeepEdgesAndBottomVisible", () -> FormatRenderingTests.mixedRasterPages(this));
        run("longStripsRecoverAfterBackgroundTrim", () -> FormatRenderingTests.longStripsRecoverAfterBackgroundTrim(this));
        run("retiringPrefetchKeepsItsReservation", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.retiringPrefetchKeepsItsReservation(this));
        run("memoryFailureChoosesCheaperPixels", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.memoryFailureChoosesCheaperPixels(this));
        run("correctedGeometryRecoversAfterOom", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.correctedGeometryCanRecoverAfterOom(this));
        run("coarseOomRetriesVisibleLevel", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.coarseOomRetriesTheVisibleLevel(this));
        run("coarseCoveragePrecedesBlockedDetail", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.coarseCoveragePrecedesBlockedDetail(this));
        run("extractedPagesSurviveDecoderEviction", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.extractedPagesSurviveDecoderEviction(this));
        run("visibleAndBackingPixelsShareSessionCeiling", io.github.jnesew.comicviewer.render.RenderingRecoveryTests::visibleAndBackingPixelsShareTheSessionCeiling);
        run("latestVisibleDemandDropsObsoleteQueue", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.latestVisibleDemand(this));
        run("trimAndCloseDoNotBlockOrRepublish", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.trimAndCloseDoNotWaitForDecode(this));
        run("retiringDecodersKeepSessionConcurrencyBounded", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.retiredWorkKeepsSessionConcurrencyBounded(this));
        run("visibleFailuresRecoverWithoutPollingDraws", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.visibleFailuresRetryWithoutPollingDraws(this));
        run("visibleOomPreservesHealthyDemand", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.visibleOomKeepsHealthyDemand(this));
        run("speculativeOomPreservesVisibleDemand", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.speculativeOomKeepsVisibleDemand(this));
        run("queuedWorkDropsObsoleteDemand", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.queuedWorkDropsObsoleteDemand(this));
        run("pressureDiscardRefillsUnchangedPlan", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.pressureDiscardCanRefillSamePlan(this));
        run("rasterPreviewFromOnePageRead", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.rasterPreviewFromOnePageRead(this));
        run("previewTrimDisposesInflightOutput", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.previewTrimRejectsInFlightOutput(this));
        run("indexContinuesPastUnreadablePage", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.indexContinuesPastBadPage(this));
        run("indexRefreshPreservesContinuousMotion", () -> ReaderGeometryTests.indexingPreservesContinuousMotion(this));
        run("coalescedCoverReachesReboundView", () -> io.github.jnesew.comicviewer.ui.CoverRecoveryTests.coalescedDecodeReachesCurrentView(this));
        run("prefetchPlanTracksCropAndDimensions", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.planReuseTracksClipAndDimensions(this));
        run("renderedLevelsReuseResidentPixels", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.renderedLevelsReuseResidentCoverage(this));
        run("fallbackDecodesAlreadyExtractedFile", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.fallbackUsesExtractedFile(this));
        run("prefetchPreservesVisibleDecoderWorkingSet", () -> io.github.jnesew.comicviewer.render.RenderingRecoveryTests.speculativePagesPreserveVisibleDecoders(this));
        run("obsoleteCoverQueueIsCancelled", () -> io.github.jnesew.comicviewer.ui.CoverRecoveryTests.obsoleteQueuedCoversDoNotDecode(this));
        run("backgroundCoversDisposeAndResume", () -> io.github.jnesew.comicviewer.ui.CoverRecoveryTests.backgroundTrimDisposesAndResumes(this));
        run("maximumHeightPdfPreviewAndBottom", () -> FormatRenderingTests.tallPdfPreview(this));
        run("platformXmlRejectsDtdAndExternalEntities", FormatRenderingTests::platformXmlSecurity);
        run("largeContinuousCollectionScrollsPrecisely", () -> ReaderGeometryTests.longCollectionScrollsPrecisely(this));
        run("latePageDimensionsDoNotStretchCachedTiles", () -> FormatRenderingTests.dimensionsArrivingAfterFirstDraw(this));
        run("actualImageBoundsOverrideProvisionalMetadata", () -> FormatRenderingTests.actualImageBoundsAreValidated(this));
        run("unicodeMetadataAndReadingState", this::metadata);
        run("indexReplacementRollsBack", this::indexRollback);
        run("canonicalRelinkMovesDependentRows", this::relink);
        run("exactDuplicateMergePreservesUserChoices", this::merge);
        run("lostAccessIsNotConfirmedMissing", this::missing);
        run("forgetRollsBackAndNeverDeletesSourceFile", this::forget);
        run("readerOverridesSurviveProgressSaves", this::readerDefaults);
        run("explicitReadAndNewSeriesIssues", this::readStatus);
        run("verifiedReconnectionPreservesState", this::verifiedReconnection);
        run("staleOrUnverifiedHashNeverRelinks", this::unverifiedReconnection);
        run("speculativeCacheEnforcesSharedCeilingAndPromotion", this::speculativeCache);
        run("deviceBufferingDefaultPreservesExplicitChoices", this::bufferingPreferences);
        run("wideScanHalfClipsTilesAndPreservesPage",
                () -> RasterRenderingTests.splitSpreadClipsSourceTilesAndKeepsPageIdentity(this));
        run("rasterBackwardTurnRetainsDisplacedTiles",
                () -> RasterRenderingTests.backwardTurn(this));
        run("rasterSamplingTransitionsKeepCachedCoverage",
                () -> RasterRenderingTests.samplingTransitions(this));
        run("coverageMetricsSeparateCachedFallbackFromDarkPlaceholders",
                () -> RasterRenderingTests.fallbackCoverageMetrics(this));
        run("stationaryPrefetchRefillsWithinSharedBudget",
                () -> RasterRenderingTests.stationaryRefill(this));
        run("nearFrameReplacesFartherPixelsWithinSharedReservations",
                io.github.jnesew.comicviewer.render.PriorityBufferingTests::replacementAndReservations);
        run("cancelledOwnersAndBackgroundCannotPublishReservedPixels",
                io.github.jnesew.comicviewer.render.PriorityBufferingTests::stalePublicationAndPressure);
        run("runningPrefetchSatisfiesVisibleRequestAfterNavigation",
                () -> io.github.jnesew.comicviewer.render.PriorityBufferingTests.runningPrefetchBecomesVisible(this));
        run("prefetchRecoversAfterAdmissionOutOfMemory",
                () -> io.github.jnesew.comicviewer.render.PriorityBufferingTests.prefetchRecoversAfterAdmissionOutOfMemory(this));
        run("manualZoomPrefetchMatchesTheNextFrameCrop",
                () -> io.github.jnesew.comicviewer.render.PriorityBufferingTests.manualZoomPreparesTheNextVisibleCrop(this));
        run("replacedPrefetchRetriesOnlyForNearerUseOrNewGeneration",
                () -> io.github.jnesew.comicviewer.render.PriorityBufferingTests.replacedPrefetchWaitsForNearerUseOrNewGeneration(this));
        run("upgradeVersionOneToEleven", this::upgrade);
        run("folderCollectionMigratesOnce", () -> new LibraryFeatureTests(this, db).preferencesMigration());
        run("seriesFavoritesAreIndependent", () -> new LibraryFeatureTests(this, db).seriesFavorites());
        run("upgradeVersionTenPreservesLibrary", () -> new LibraryFeatureTests(this, db).upgradeTen());
        run("availabilityAcrossIndependentScanTimestamps", () -> new LibraryFeatureTests(this, db).sourceAvailability());
        run("sharedCopiesPreserveStateAFirst", () -> new LibraryFeatureTests(this, db).sharedCopies(false));
        run("sharedCopiesPreserveStateBFirst", () -> new LibraryFeatureTests(this, db).sharedCopies(true));
        run("accessLossAndReaderBusyRemoval", () -> new LibraryFeatureTests(this, db).failuresAndBusyRemoval());
        run("differentBytesAndIncompleteTraversalStaySeparate", () -> new LibraryFeatureTests(this, db).conservativeAndPartial());
        run("partialCursorExtrasDoNotConfirmMissingComics", () -> new LibraryFeatureTests(this, db).incompleteCursorExtras());
        run("failedReplacementsPreserveSavedState", () -> new LibraryFeatureTests(this, db).failedReplacementsPreserveSavedState());
        run("scannedSeriesChoiceSurvivesMerge", () -> new LibraryFeatureTests(this, db).duplicateSeriesChoice(false));
        run("standaloneChoiceSurvivesMerge", () -> new LibraryFeatureTests(this, db).duplicateSeriesChoice(true));
        run("manualOpenDropsObsoleteFingerprint", () -> new LibraryFeatureTests(this, db).singleImportReplacesFingerprint());
        run("manualOpenDetectsSamePrefixReplacement", () -> new LibraryFeatureTests(this, db).singleImportDetectsChangedTail());
        run("canonicalReplacementDetachesOldCopies",
                () -> new LibraryFeatureTests(this, db).replacementDetachesOldCopies());
        run("scannerPreservesReadingStateWhenReplacementMatchesManual",
                () -> new LibraryFeatureTests(this, db).replacedScannedComicDoesNotMerge());
        run("duplicateVerificationExpiresOnUnverifiedReimport",
                () -> new LibraryFeatureTests(this, db).unverifiedReimportInvalidatesProof());
        run("unrelatedScanPreservesManualFingerprint", () -> new LibraryFeatureTests(this, db).unrelatedScanPreservesManualFingerprint());
        run("manualOpenReindexesWhenFullReadFails", () -> new LibraryFeatureTests(this, db).unverifiedManualReimportReindexes(false));
        run("manualImportReindexesOverHashBudget", () -> new LibraryFeatureTests(this, db).unverifiedManualReimportReindexes(true));
        run("cancelledOpenCanRetrySameUri", () -> new LibraryFeatureTests(this, db).cancelledOpenCanRetrySameUri());
        run("overlappingFoldersAndCancelledScan", () -> new LibraryFeatureTests(this, db).overlapAndCancellation());
        run("independentManualCopySurvivesFolderRemoval", () -> new LibraryFeatureTests(this, db).independentManualCopy());
        run("removeSourceDuringActiveProviderTraversal", () -> new LibraryFeatureTests(this, db).removeDuringTraversal());
        run("restartDuringScanAndCoalesceRepeatedRequests", () -> new LibraryFeatureTests(this, db).restartDuringTraversal());
        run("appearancePreservesReaderBackgroundAndContrast", () -> AppearanceTests.preferencesAndPalettes(this));
        run("seriesSearchAndFilterSurviveRecreation", () -> LibraryNavigationTests.recreation(this, db));
        run("incompleteScanWarningSurvivesSiblingCompletion",
                () -> new LibraryFeatureTests(this, db).incompleteScanNotices());
        run("mainLibraryOnlyShowsIncompleteScanNotices", () -> LibraryNavigationTests.scanNotices(this, db));
        run("compactSeriesCoverAlignmentAfterScrolling", () -> LibraryNavigationTests.seriesCoversStayAligned(this, db));
        run("mixedPdfAndComicCoverAlignmentAfterScrolling", () -> LibraryNavigationTests.mixedTitleCoversStayAligned(this, db));
        run("hybridCardStatusAndIssueBadgesSurviveRecycling",
                () -> io.github.jnesew.comicviewer.ui.LibraryCardTests.hybridStatusAndBadges(this));
        run("rescanReaddsForgottenComics", () -> new LibraryFeatureTests(this, db).rescanReaddsForgottenComics());
        Bundle result = new Bundle();
        result.putString("stream", "\n" + (TOTAL - failed) + "/" + TOTAL + " database tests passed\n");
        finish(Activity.RESULT_OK, result);
    }

    private interface TestCase {
        void run() throws Exception;
    }

    private void run(String name, TestCase test) {
        Bundle status = new Bundle();
        status.putString("id", "InstrumentationTestRunner");
        status.putString("class", getClass().getName());
        status.putString("test", name);
        status.putInt("numtests", TOTAL);
        status.putInt("current", ++current);
        sendStatus(1, status);
        try {
            getTargetContext().deleteDatabase(NAME);
            db = new LibraryDatabase(getTargetContext(), NAME);
            test.run();
            status.putString("stream", ".");
            sendStatus(0, status);
        } catch (Throwable error) {
            failed++;
            status.putString("stack", Log.getStackTraceString(error));
            status.putString("stream", "\n" + name + ": " + error + "\n");
            sendStatus(-2, status);
        } finally {
            if (db != null) db.close();
            getTargetContext().deleteDatabase(NAME);
        }
    }

    private void metadata() {
        db.ensureImported("comic", "Ääni 漫画 🦊", 100, 200);
        db.applyDetectedSeries("comic", "Sarja 日本", "2", "", "");
        ReadingProgress p = db.get("comic");
        p.page = 3; p.pageCount = 20; p.scrollRatio = .25f; p.zoom = 1.5f;
        p.zoomGesturesLocked = true; p.lastOpened = 123;
        db.saveReadingProgress(p);
        db.toggleFavorite("comic"); db.toggleBookmark("comic", 3);
        db.setReadingDirection("comic", "rtl");
        db.setComicMetadata("comic", "Oma nimi 🦊", LibraryDatabase.SERIES_MANUAL, "Oma sarja", "2.5");
        db.ensureImported("comic", "Renamed source", 100, 200);
        p = db.get("comic");
        equal("Oma nimi 🦊", p.title); equal("Renamed source", p.originalTitle);
        equal("Oma sarja", p.seriesTitle); equal("2.5", p.seriesNumber);
        equal(3, p.page); equal(.25f, p.scrollRatio); equal(1.5f, p.zoom);
        check(p.zoomGesturesLocked && p.favorite && p.titleOverride);
        equal("rtl", p.readingDirection); check(db.isBookmarked("comic", 3));
        db.useAutomaticSeries("comic");
        equal("Sarja 日本", db.get("comic").seriesTitle);
        db.setManualSeries("comic", "", "");
        equal(0L, db.get("comic").seriesId);
    }

    private void indexRollback() {
        db.ensureImported("comic", "Comic", 100, 200);
        db.replacePageIndex("comic", List.of(new PageInfo("old.png", 12, 34)));
        boolean failed = false;
        try {
            db.replacePageIndex("comic", Arrays.asList(new PageInfo("new.png", 56, 78), null));
        } catch (NullPointerException expected) { failed = true; }
        check(failed);
        equal("old.png", db.pageIndex("comic").get(0).name);
        equal(1, db.get("comic").pageCount); check(db.get("comic").indexComplete);
    }

    private void relink() {
        seed("old", 10);
        db.toggleBookmark("old", 2);
        db.replacePageIndex("old", List.of(new PageInfo("page.png", 50, 70)));
        check(db.relinkCanonicalUri("old", "new"));
        check(db.get("old").uri.isEmpty()); equal("new", db.get("new").uri);
        check(db.isBookmarked("new", 2)); equal(1, db.pageIndex("new").size());
        equal("new", db.scannedFile("old-source").canonicalUri);
        db.ensureImported("occupied", "Occupied", 1, 1);
        check(!db.relinkCanonicalUri("new", "occupied"));
        check(db.isBookmarked("new", 2));
    }

    private void merge() {
        db.ensureImported("canonical", "Original", 100, 200); db.markManualSource("canonical");
        db.setComicMetadata("canonical", "My title", LibraryDatabase.SERIES_MANUAL, "Mine", "7");
        db.toggleBookmark("canonical", 1);
        seed("duplicate", 10);
        db.setManualSeries("duplicate", "Another series", "42");
        ReadingProgress p = db.get("duplicate"); p.page = 5; p.pageCount = 10; p.lastOpened = 99;
        db.saveReadingProgress(p); db.toggleFavorite("duplicate"); db.toggleBookmark("duplicate", 4);
        db.setReadStatus("canonical", true);
        db.setReadStatus("duplicate", false);
        db.getWritableDatabase().execSQL("UPDATE progress SET read_status_changed_at=1 " +
                "WHERE uri='canonical'");
        db.getWritableDatabase().execSQL("UPDATE progress SET read_status_changed_at=2 " +
                "WHERE uri='duplicate'");
        db.setLibraryFingerprint("duplicate", 100, "sample", "full");
        long generation = db.captureVerificationGeneration();
        check(db.mergeExactDuplicate(db.get("canonical"), db.get("duplicate"),
                generation, "sample", "full", null).merged);
        db.close();
        db.applyDetectedSeries("canonical", "", "", "folder", "Detected series");
        p = db.get("canonical"); equal("My title", p.title); equal("Mine", p.seriesTitle);
        equal("7", p.seriesNumber); equal(LibraryDatabase.SERIES_MANUAL, p.seriesOverride);
        equal(5, p.page); check(p.favorite && p.manualSource && !p.read);
        equal(List.of(1, 4), db.bookmarks("canonical"));
        check(db.get("duplicate").uri.isEmpty());
        equal("canonical", db.scannedFile("duplicate-source").canonicalUri);
    }

    private void missing() {
        seed("comic", 10);
        db.markFolderUnavailable("tree");
        check(!db.get("comic").available);
        check(db.confirmedMissingItems("tree").isEmpty());
        db.finishFolderScan("tree", 20);
        equal(1, db.confirmedMissingItems("tree").size());
        db.touchScannedFile("comic-source", "comic", "comic.cbz", 100, 200, 30);
        db.finishFolderScan("tree", 30);
        check(db.get("comic").available); check(db.confirmedMissingItems("tree").isEmpty());
    }

    private void forget() {
        java.io.File source = new java.io.File(getTargetContext().getCacheDir(), "refactor-source.cbz");
        try {
            check(source.createNewFile() || source.isFile());
            String uri = android.net.Uri.fromFile(source).toString();
            seed(uri, 10); seed("second", 10); db.toggleBookmark(uri, 2);
            db.getWritableDatabase().execSQL("CREATE TRIGGER reject_delete BEFORE DELETE ON progress " +
                    "WHEN OLD.uri='second' BEGIN SELECT RAISE(ABORT, 'test rollback'); END");
            boolean rolledBack = false;
            try { db.forgetAll(List.of(uri, "second")); }
            catch (android.database.SQLException expected) { rolledBack = true; }
            check(rolledBack); check(db.isBookmarked(uri, 2)); check(!db.get(uri).uri.isEmpty());
            db.getWritableDatabase().execSQL("DROP TRIGGER reject_delete");
            db.forgetAll(List.of(uri, "second"));
            check(db.get(uri).uri.isEmpty()); check(db.bookmarks(uri).isEmpty());
            check(source.isFile());
        } catch (java.io.IOException error) { throw new AssertionError(error); }
        finally { source.delete(); }
    }

    private void readerDefaults() {
        db.ensureImported("comic", "Comic", 12, 50);
        ReadingProgress p = db.get("comic");
        check(!p.readingModeOverride && !p.readingDirectionOverride);
        db.setReadingMode("comic", "continuous", true);
        db.setReadingDirection("comic", "auto", true);
        db.saveReadingProgress(p);
        p = db.get("comic");
        check(p.readingModeOverride && p.readingDirectionOverride);
        equal("continuous", p.readingMode);
        equal("auto", p.readingDirection);
        db.setReadingMode("comic", "spread", false);
        db.setReadingDirection("comic", "rtl", false);
        p = db.get("comic");
        check(!p.readingModeOverride && !p.readingDirectionOverride);
    }

    private void readStatus() {
        db.ensureImported("a", "Issue A", 12, 50);
        db.ensureImported("b", "Issue B", 12, 50);
        db.applyDetectedSeries("a", "Series", "1", "", "");
        db.applyDetectedSeries("b", "Series", "2", "", "");
        ReadingProgress stale = db.get("a");
        stale.page = 9; stale.pageCount = 10; stale.lastOpened = 12;
        db.saveReadingProgress(stale);
        check(!db.get("a").read);
        check(db.setReadStatus("a", true));
        db.saveReadingProgress(stale);
        check(db.get("a").read); equal(9, db.get("a").page);

        long seriesId = db.get("a").seriesId;
        check(seriesId > 0);
        equal(2, db.setSeriesReadStatus(seriesId, true));
        db.ensureImported("c", "Issue C", 12, 50);
        db.applyDetectedSeries("c", "Series", "0", "", "");
        check(!db.get("c").read);
        equal(3, db.seriesIssues(seriesId).size());
        equal(2, db.library("", LibraryDatabase.SORT_RECENT,
                LibraryDatabase.FILTER_COMPLETED).size());
        equal(1, db.library("", LibraryDatabase.SORT_RECENT,
                LibraryDatabase.FILTER_NEW).size());
        check(db.setReadStatus("a", false));
        db.saveReadingProgress(stale);
        check(!db.get("a").read); equal(9, db.get("a").page);
        equal(1, db.library("", LibraryDatabase.SORT_RECENT,
                LibraryDatabase.FILTER_READING).size());
    }

    private void verifiedReconnection() {
        seed("old", 10);
        db.setComicMetadata("old", "Edited", LibraryDatabase.SERIES_MANUAL, "My Series", "3");
        db.setReadingMode("old", "continuous", true);
        db.setReadingDirection("old", "rtl", true);
        db.toggleFavorite("old");
        db.toggleBookmark("old", 2);
        db.setReadStatus("old", true);
        db.replacePageIndex("old", List.of(new PageInfo("page.png", 12, 18)));
        ReadingProgress progress = db.get("old");
        progress.page = 2; progress.lastOpened = 123;
        db.saveReadingProgress(progress);
        LibraryDatabase.ScannedFile original = db.scannedFile("old-source");
        original.documentSize = 100; original.documentModified = 200;
        db.upsertScannedFile(original);
        check(db.retainScannedFingerprint(original, db.captureVerificationGeneration(), "prefix", "entire-archive"));
        original = db.scannedFile("old-source");
        db.finishFolderScan("tree", 20);
        check(!db.get("old").available);
        LibraryDatabase.ScannedFile replacement = source("new", 30);
        replacement.documentSize = 100; replacement.documentModified = 200;
        replacement.sampleSignature = "prefix";
        replacement.contentFingerprint = "entire-archive";
        check(db.reconnectByFingerprint("old", original, replacement));
        db.finishFolderScan("tree", 30);
        check(db.get("old").uri.isEmpty());
        progress = db.get("new");
        equal("Edited", progress.title); equal("My Series", progress.seriesTitle);
        equal(2, progress.page); equal(123L, progress.lastOpened);
        check(progress.favorite && progress.read && progress.available);
        check(progress.readingModeOverride && progress.readingDirectionOverride);
        equal("continuous", progress.readingMode); equal("rtl", progress.readingDirection);
        check(db.isBookmarked("new", 2)); equal(1, db.pageIndex("new").size());
        equal("new", db.scannedFile("old-source").canonicalUri);
        equal(1, db.library("", LibraryDatabase.SORT_RECENT,
                LibraryDatabase.FILTER_COMPLETED).size());

        db.ensureImported("manual", "Picked issue", 100, 200);
        db.markManualSource("manual");
        db.setLibraryFingerprint("manual", 100, "manual-prefix", "manual-full");
        db.toggleBookmark("manual", 1);
        LibraryDatabase.ScannedFile discovered = source("moved-manual", 40);
        discovered.documentSize = 100; discovered.documentModified = 200;
        discovered.sampleSignature = "manual-prefix";
        discovered.contentFingerprint = "manual-full";
        check(db.reconnectByFingerprint("manual", null, discovered));
        check(db.get("manual").uri.isEmpty());
        check(!db.get("moved-manual").manualSource);
        check(db.isBookmarked("moved-manual", 1));
    }

    private void unverifiedReconnection() {
        seed("old", 10);
        LibraryDatabase.ScannedFile original = db.scannedFile("old-source");
        original.documentSize = 100; original.documentModified = 200;
        db.upsertScannedFile(original);
        LibraryDatabase.ScannedFile replacement = source("new", 30);
        replacement.contentFingerprint = "entire-archive";
        check(!db.reconnectByFingerprint("old", original, replacement));
        check(db.retainScannedFingerprint(original, db.captureVerificationGeneration(), "prefix", "entire-archive"));
        replacement.contentFingerprint = "different-content";
        check(!db.reconnectByFingerprint("old", original, replacement));
        replacement.contentFingerprint = "entire-archive";
        original = db.scannedFile("old-source");
        db.ensureImported("new", "Other book", 100, 200);
        check(!db.reconnectByFingerprint("old", original, replacement));
        check(!db.get("old").uri.isEmpty());
        db.forget("old");
        check(!db.retainScannedFingerprint(original, db.captureVerificationGeneration(), "prefix", "entire-archive"));
    }

    private void bufferingPreferences() {
        String file = "buffering-preference-instrumentation";
        android.content.Context context = getTargetContext();
        context.deleteSharedPreferences(file);
        try {
            ReaderPreferences capable = new ReaderPreferences(context, file, BufferingPolicy.HIGH);
            equal(BufferingPolicy.DEVICE_DEFAULT, capable.bufferingChoice());
            equal(BufferingPolicy.HIGH, capable.bufferingLevel());
            capable.setBufferingLevel(BufferingPolicy.STANDARD);
            equal(BufferingPolicy.STANDARD,
                    new ReaderPreferences(context, file, BufferingPolicy.HIGH).bufferingLevel());
            capable.setBufferingLevel(BufferingPolicy.INCREASED);
            equal(BufferingPolicy.INCREASED,
                    new ReaderPreferences(context, file, BufferingPolicy.STANDARD).bufferingLevel());
            capable.setBufferingLevel(BufferingPolicy.DEVICE_DEFAULT);
            equal(BufferingPolicy.HIGH, capable.bufferingLevel());
            equal(BufferingPolicy.STANDARD,
                    new ReaderPreferences(context, file, BufferingPolicy.STANDARD).bufferingLevel());
        } finally {
            context.deleteSharedPreferences(file);
        }
    }

    private void speculativeCache() {
        java.util.concurrent.atomic.AtomicLong availableHeap =
                new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        RenderCoordinator cache = new RenderCoordinator(512L * 1024L * 1024L,
                BufferingPolicy.INCREASED, availableHeap::get);
        Object firstOwner = new Object();
        Object secondOwner = new Object();
        android.graphics.Bitmap tile = android.graphics.Bitmap.createBitmap(
                1024, 1024, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            for (int i = 0; i < 9; i++) {
                cache.put(i < 5 ? firstOwner : secondOwner, new TileKey(i, 1, 1f, 0, 0, 1000, 1000), tile);
                check(cache.usedBytes() <= cache.limitBytes());
            }
            check(cache.take(firstOwner, new TileKey(0, 1, 1f, 0, 0, 1000, 1000)) == null);
            check(cache.take(secondOwner, new TileKey(8, 1, 1f, 0, 0, 1000, 1000)) == tile);
            long retained = cache.usedBytes();
            cache.removeOwner(firstOwner);
            check(cache.usedBytes() <= retained);
            availableHeap.set(0L);
            check(!cache.beginSpeculativeDecode());
            cache.put(secondOwner, new TileKey(9, 1, 1f, 0, 0, 1000, 1000), tile);
            equal(0L, cache.usedBytes());
            cache.setLevel(BufferingPolicy.STANDARD);
            equal(0L, cache.usedBytes());
            check(!cache.enabled());
        } finally {
            cache.clear();
            tile.recycle();
        }
    }

    private void upgrade() {
        db.close(); getTargetContext().deleteDatabase(NAME);
        try (SQLiteDatabase old = getTargetContext().openOrCreateDatabase(NAME, 0, null)) {
            old.execSQL("CREATE TABLE progress (uri TEXT PRIMARY KEY,title TEXT NOT NULL," +
                    "page INTEGER NOT NULL DEFAULT 0,page_count INTEGER NOT NULL DEFAULT 0," +
                    "scroll_ratio REAL NOT NULL DEFAULT 0,zoom_mode TEXT NOT NULL DEFAULT 'fit_width'," +
                    "zoom REAL NOT NULL DEFAULT 1,reading_mode TEXT NOT NULL DEFAULT 'single'," +
                    "last_opened INTEGER NOT NULL DEFAULT 0)");
            old.execSQL("CREATE TABLE bookmarks (uri TEXT NOT NULL,page INTEGER NOT NULL," +
                    "created INTEGER NOT NULL,PRIMARY KEY(uri,page))");
            old.execSQL("INSERT INTO progress(uri,title,page,page_count,last_opened) " +
                    "VALUES('legacy','Vanha 🦊',4,30,123)");
            old.execSQL("INSERT INTO progress(uri,title,page,page_count,last_opened) " +
                    "VALUES('legacy-read','Read',4,5,123)");
            old.execSQL("INSERT INTO progress(uri,title,page,page_count,last_opened) " +
                    "VALUES('legacy-new','New',0,1,0)");
            old.execSQL("INSERT INTO bookmarks VALUES('legacy',4,123)");
            old.setVersion(1);
        }
        db = new LibraryDatabase(getTargetContext(), NAME);
        ReadingProgress p = db.get("legacy");
        equal(13, db.getReadableDatabase().getVersion()); equal("Vanha 🦊", p.originalTitle);
        equal(4, p.page); equal(30, p.pageCount); equal(123L, p.addedAt);
        check(p.manualSource && p.available && !p.titleOverride);
        check(p.readingModeOverride && !p.readingDirectionOverride);
        check(!p.read && db.get("legacy-read").read && !db.get("legacy-new").read);
        check(db.isBookmarked("legacy", 4));
        try (Cursor c = db.getReadableDatabase().rawQuery("PRAGMA integrity_check", null)) {
            check(c.moveToFirst()); equal("ok", c.getString(0));
        }
    }

    private void seed(String uri, long seen) {
        db.ensureImported(uri, "Comic", 100, 200);
        db.upsertScannedFile(source(uri, seen));
    }
    private static LibraryDatabase.ScannedFile source(String uri, long seen) {
        LibraryDatabase.ScannedFile f = new LibraryDatabase.ScannedFile();
        f.sourceIdentity = uri + "-source"; f.treeUri = "tree"; f.documentId = uri;
        f.documentUri = uri; f.canonicalUri = uri; f.lastSeen = seen;
        return f;
    }
    private static void check(boolean value) { if (!value) throw new AssertionError("Condition failed"); }
    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
    }
}
