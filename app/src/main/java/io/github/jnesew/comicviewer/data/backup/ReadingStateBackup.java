package io.github.jnesew.comicviewer.data.backup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.jnesew.comicviewer.util.InputLimits;

/** Logical reading state only: no source paths, titles, settings, or document data. */
public record ReadingStateBackup(List<ReadingStateBackup.Title> titles) {
    public static final int VERSION = 1;
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    public static final int MAX_TITLES = 2_000;
    public static final int MAX_BOOKMARKS = 20_000;
    // Last millisecond in year 9999, well beyond any real reading timestamp.
    private static final long MAX_TIMESTAMP = 253402300799999L;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    public ReadingStateBackup {
        Objects.requireNonNull(titles);
        if (titles.size() > MAX_TITLES) throw invalid();
        titles = Collections.unmodifiableList(new ArrayList<>(titles));
        Set<String> seen = new HashSet<>();
        int count = 0;
        for (Title title : titles) {
            if (!seen.add(title.sha256()) ||
                    (count += title.bookmarks().size()) > MAX_BOOKMARKS) throw invalid();
        }
    }

    public static boolean isFullDigest(String digest) {
        return digest != null && SHA256.matcher(digest).matches();
    }

    public record Position(int page, float scrollRatio, long lastOpened) {
        public Position {
            checkPage(page);
            checkTimestamp(lastOpened);
            if (!Float.isFinite(scrollRatio) || scrollRatio < 0f || scrollRatio > 1f) throw invalid();
        }
    }

    public record ReadStatus(boolean read, long changedAt) {
        public ReadStatus {
            checkTimestamp(changedAt);
        }
    }

    public record Bookmark(int page, long created) {
        public Bookmark {
            checkPage(page);
            checkTimestamp(created);
        }
    }

    public record Title(String sha256, Position position, ReadStatus readStatus,
                        boolean favorite, List<Bookmark> bookmarks) {
        public Title {
            if (!isFullDigest(sha256)) throw invalid();
            Objects.requireNonNull(position);
            Objects.requireNonNull(readStatus);
            Objects.requireNonNull(bookmarks);
            if (bookmarks.size() > InputLimits.MAX_PAGES) throw invalid();
            bookmarks = Collections.unmodifiableList(new ArrayList<>(bookmarks));
            Set<Integer> pages = new HashSet<>();
            for (Bookmark bookmark : bookmarks) {
                if (!pages.add(bookmark.page())) throw invalid();
            }
        }
    }

    /** Targeted merge plan. Null fields mean leave the local values unchanged. */
    public record Merge(Position position, ReadStatus readStatus, boolean setFavorite,
                        List<Bookmark> bookmarks, int skippedPositions, int skippedBookmarks) {}

    /**
     * Decide what can be merged into an exact, uniquely matched local document.
     * Bookmarks returned here are inserted with conflict-ignore; local duplicates win.
     */
    public static Merge merge(Title imported, long localLastOpened,
                              ReadStatus localStatus, boolean localFavorite, int localPageCount) {
        boolean newerPosition = imported.position().lastOpened() > localLastOpened;
        boolean validPosition = imported.position().page() < localPageCount;
        Position position = newerPosition && validPosition ? imported.position() : null;

        ReadStatus incoming = imported.readStatus();
        boolean preserveLegacyCompletion = incoming.changedAt() == 0L &&
                localStatus.changedAt() == 0L && incoming.read() && !localStatus.read();
        ReadStatus status = incoming.changedAt() > localStatus.changedAt() || preserveLegacyCompletion
                ? incoming : null;

        List<Bookmark> bookmarks = new ArrayList<>();
        int skipped = 0;
        for (Bookmark bookmark : imported.bookmarks()) {
            if (bookmark.page() < localPageCount) bookmarks.add(bookmark);
            else skipped++;
        }
        return new Merge(position, status, imported.favorite() && !localFavorite,
                Collections.unmodifiableList(bookmarks), newerPosition && !validPosition ? 1 : 0, skipped);
    }

    private static void checkPage(int page) {
        if (page < 0 || page >= InputLimits.MAX_PAGES) throw invalid();
    }

    private static void checkTimestamp(long timestamp) {
        if (timestamp < 0 || timestamp > MAX_TIMESTAMP) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid reading state backup.");
    }
}
