package io.github.jnesew.comicviewer.data.backup;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Bookmark;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Position;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.ReadStatus;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Title;
import io.github.jnesew.comicviewer.util.InputLimits;

import static org.junit.Assert.*;

public final class ReadingStateBackupTest {
    private static final String HASH = "a".repeat(64);

    @Test public void identityRequiresExactLowercaseSha256AndNoDuplicateEntries() {
        assertTrue(ReadingStateBackup.isFullDigest(HASH));
        for (String invalid : List.of("content://provider/book", "a".repeat(63), "A".repeat(64))) {
            assertFalse(ReadingStateBackup.isFullDigest(invalid));
            assertThrows(IllegalArgumentException.class, () -> new Title(invalid,
                    new Position(0, 0f, 0), new ReadStatus(false, 0), false, List.of()));
        }
        Title entry = title(0, 0, false, 0, false, List.of());
        assertThrows(IllegalArgumentException.class,
                () -> new ReadingStateBackup(List.of(entry, entry)));
    }

    @Test public void validateBoundsAndDuplicateBookmarks() {
        assertThrows(IllegalArgumentException.class, () -> new Position(0, Float.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> new Position(0, 1.01f, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new Position(InputLimits.MAX_PAGES, 0f, 0));
        assertThrows(IllegalArgumentException.class, () -> new ReadStatus(true, -1));
        assertThrows(IllegalArgumentException.class, () -> new ReadStatus(true, Long.MAX_VALUE));
        assertThrows(IllegalArgumentException.class,
                () -> title(0, 0, false, 0, false, List.of(new Bookmark(1, 0), new Bookmark(1, 2))));
        List<Bookmark> bookmarks = new ArrayList<>();
        for (int p = 0; p < InputLimits.MAX_PAGES; p++) {
            bookmarks.add(new Bookmark(p, 0));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new ReadingStateBackup(List.of(title(0, 0, false, 0, false, bookmarks),
                        new Title("b".repeat(64), new Position(0, 0f, 0),
                                new ReadStatus(false, 0), false, List.of(new Bookmark(0, 0))))));
    }

    @Test public void localTiesWinProgressAndExplicitStatusWithoutUndoingFavorite() {
        Title entry = title(5, 50, true, 60, false, List.of());
        var merge = ReadingStateBackup.merge(entry, 50, new ReadStatus(false, 60), true, 10);
        assertNull(merge.position());
        assertNull(merge.readStatus());
        assertFalse(merge.setFavorite());
    }

    @Test public void positionStatusAndFavoriteMergeIndependently() {
        Title entry = title(4, 50, false, 60, true, List.of(new Bookmark(3, 10)));
        var merge = ReadingStateBackup.merge(entry, 80, new ReadStatus(true, 59), false, 8);
        assertNull(merge.position());
        assertEquals(new ReadStatus(false, 60), merge.readStatus());
        assertTrue(merge.setFavorite());
        assertEquals(entry.bookmarks(), merge.bookmarks());

        merge = ReadingStateBackup.merge(entry, 49, new ReadStatus(true, 61), false, 8);
        assertEquals(entry.position(), merge.position());
        assertNull(merge.readStatus());
    }

    @Test public void noClampingOutOfRangePagesAndNoOverwritingExplicitUnreadByLegacyCompletion() {
        Title entry = title(9, 50, true, 0, false,
                List.of(new Bookmark(2, 10), new Bookmark(9, 12)));
        var merge = ReadingStateBackup.merge(entry, 1, new ReadStatus(false, 1), false, 3);
        assertNull(merge.position());
        assertNull(merge.readStatus());
        assertEquals(1, merge.skippedPositions());
        assertEquals(1, merge.skippedBookmarks());
        assertEquals(List.of(new Bookmark(2, 10)), merge.bookmarks());

        merge = ReadingStateBackup.merge(entry, 1, new ReadStatus(false, 0), false, 10);
        assertEquals(new ReadStatus(true, 0), merge.readStatus());
    }

    private static Title title(int page, long opened, boolean read, long statusAt,
                               boolean favorite, List<Bookmark> bookmarks) {
        return new Title(HASH, new Position(page, .25f, opened), new ReadStatus(read, statusAt),
                favorite, bookmarks);
    }
}
