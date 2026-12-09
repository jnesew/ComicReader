package io.github.jnesew.comicviewer.data.backup;

import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Bookmark;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Position;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.ReadStatus;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Title;
import io.github.jnesew.comicviewer.util.InputLimits;

/** Fixed-depth, typed format for explicit local reading-state exports. */
public final class ReadingStateBackupJson {
    private ReadingStateBackupJson() {}

    /** Read one complete UTF-8 document, rejecting unknown and duplicate fields. Closes input. */
    public static ReadingStateBackup read(InputStream input) throws IOException {
        InputStream bounded = InputLimits.bounded(input, ReadingStateBackup.MAX_BYTES,
                InputLimits.Reason.METADATA_BYTES);
        try (JsonReader json = new JsonReader(new InputStreamReader(bounded,
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)))) {
            json.setLenient(false);
            json.beginObject();
            int seen = 0;
            List<Title> titles = null;
            while (json.hasNext()) {
                switch (json.nextName()) {
                    case "version" -> {
                        seen = visit(seen, 1);
                        if (integer(json) != ReadingStateBackup.VERSION) throw invalid();
                    }
                    case "titles" -> {
                        seen = visit(seen, 2);
                        titles = readTitles(json);
                    }
                    default -> throw invalid();
                }
            }
            json.endObject();
            if (seen != 3 || json.peek() != JsonToken.END_DOCUMENT) throw invalid();
            return new ReadingStateBackup(titles);
        } catch (IllegalStateException | IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    /** Bounded by the validated model; this writes only ASCII fields and bounded numbers. Closes output. */
    public static void write(OutputStream output, ReadingStateBackup backup) throws IOException {
        try (JsonWriter json = new JsonWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8))) {
            json.beginObject();
            json.name("version").value(ReadingStateBackup.VERSION);
            json.name("titles").beginArray();
            for (Title title : backup.titles()) {
                checkInterrupted();
                json.beginObject();
                json.name("sha256").value(title.sha256());
                json.name("page").value(title.position().page());
                json.name("scrollRatio").value(title.position().scrollRatio());
                json.name("lastOpened").value(title.position().lastOpened());
                json.name("read").value(title.readStatus().read());
                json.name("readStatusChangedAt").value(title.readStatus().changedAt());
                json.name("favorite").value(title.favorite());
                json.name("bookmarks").beginArray();
                for (Bookmark bookmark : title.bookmarks()) {
                    checkInterrupted();
                    json.beginObject();
                    json.name("page").value(bookmark.page());
                    json.name("created").value(bookmark.created());
                    json.endObject();
                }
                json.endArray();
                json.endObject();
            }
            json.endArray();
            json.endObject();
        }
    }

    private static List<Title> readTitles(JsonReader json) throws IOException {
        List<Title> titles = new ArrayList<>();
        json.beginArray();
        int remainingBookmarks = ReadingStateBackup.MAX_BOOKMARKS;
        while (json.hasNext()) {
            checkInterrupted();
            if (titles.size() == ReadingStateBackup.MAX_TITLES) throw invalid();
            Title title = readTitle(json, remainingBookmarks);
            titles.add(title);
            remainingBookmarks -= title.bookmarks().size();
        }
        json.endArray();
        return titles;
    }

    private static Title readTitle(JsonReader json, int remainingBookmarks) throws IOException {
        int seen = 0;
        String hash = null;
        int page = 0;
        float ratio = 0f;
        long lastOpened = 0;
        boolean read = false;
        long changedAt = 0;
        boolean favorite = false;
        List<Bookmark> bookmarks = null;
        json.beginObject();
        while (json.hasNext()) {
            switch (json.nextName()) {
                case "sha256" -> {
                    seen = visit(seen, 1);
                    require(json, JsonToken.STRING);
                    hash = json.nextString();
                    if (!ReadingStateBackup.isFullDigest(hash)) throw invalid();
                }
                case "page" -> { seen = visit(seen, 2); page = page(json); }
                case "scrollRatio" -> {
                    seen = visit(seen, 4);
                    require(json, JsonToken.NUMBER);
                    double value = json.nextDouble();
                    if (!Double.isFinite(value) || value < 0d || value > 1d) throw invalid();
                    ratio = (float) value;
                }
                case "lastOpened" -> { seen = visit(seen, 8); lastOpened = integer(json); }
                case "read" -> {
                    seen = visit(seen, 16);
                    require(json, JsonToken.BOOLEAN);
                    read = json.nextBoolean();
                }
                case "readStatusChangedAt" -> { seen = visit(seen, 32); changedAt = integer(json); }
                case "favorite" -> {
                    seen = visit(seen, 64);
                    require(json, JsonToken.BOOLEAN);
                    favorite = json.nextBoolean();
                }
                case "bookmarks" -> { seen = visit(seen, 128); bookmarks = readBookmarks(json, remainingBookmarks); }
                default -> throw invalid();
            }
        }
        json.endObject();
        if (seen != 255) throw invalid();
        return new Title(hash, new Position(page, ratio, lastOpened), new ReadStatus(read, changedAt),
                favorite, bookmarks);
    }

    private static List<Bookmark> readBookmarks(JsonReader json, int maximum) throws IOException {
        List<Bookmark> bookmarks = new ArrayList<>();
        json.beginArray();
        while (json.hasNext()) {
            checkInterrupted();
            if (bookmarks.size() == maximum) throw invalid();
            int page = 0;
            long created = 0;
            int seen = 0;
            json.beginObject();
            while (json.hasNext()) {
                switch (json.nextName()) {
                    case "page" -> { seen = visit(seen, 1); page = page(json); }
                    case "created" -> { seen = visit(seen, 2); created = integer(json); }
                    default -> throw invalid();
                }
            }
            json.endObject();
            if (seen != 3) throw invalid();
            bookmarks.add(new Bookmark(page, created));
        }
        json.endArray();
        return bookmarks;
    }

    private static int visit(int seen, int field) throws IOException {
        if ((seen & field) != 0) throw invalid();
        return seen | field;
    }

    private static void require(JsonReader json, JsonToken expected) throws IOException {
        if (json.peek() != expected) throw invalid();
    }

    private static long integer(JsonReader json) throws IOException {
        require(json, JsonToken.NUMBER);
        // nextLong() accepts fractional/exponent representations; this format requires integers.
        return Long.parseLong(json.nextString());
    }

    private static int page(JsonReader json) throws IOException {
        long value = integer(json);
        if (value < 0 || value >= InputLimits.MAX_PAGES) throw invalid();
        return (int) value;
    }

    private static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.io.InterruptedIOException("Reading state backup was cancelled.");
        }
    }

    private static IOException invalid() {
        return new IOException("Invalid or unsupported reading state backup.");
    }
}
