package io.github.jnesew.comicviewer.data.backup;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Bookmark;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Position;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.ReadStatus;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Title;

public final class ReadingStateBackupJsonTests {
    private static final String HASH = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private ReadingStateBackupJsonTests() {}

    public static void roundTripAndMalformedInputs() {
        ReadingStateBackup original = new ReadingStateBackup(List.of(new Title(HASH,
                new Position(9, .25f, 101), new ReadStatus(true, 123), true,
                List.of(new Bookmark(9, 100)))));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            ReadingStateBackupJson.write(bytes, original);
            byte[] written = bytes.toByteArray();
            if (!original.equals(ReadingStateBackupJson.read(new ByteArrayInputStream(written)))) {
                throw new AssertionError("Backup round trip changed fields");
            }
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }

        String json = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        reject(json.replace("\"version\":1", "\"version\":2"));
        reject(json.replace("\"version\":1", "\"version\":1,\"version\":1"));
        reject(json.replace("\"version\":1", "\"version\":\"1\""));
        reject(json.replace("\"page\":9", "\"page\":2147483648"));
        reject(json.replace("\"lastOpened\":101", "\"lastOpened\":1.01e2"));
        reject(json.replace("\"scrollRatio\":0.25", "\"scrollRatio\":1.001"));
        reject(json.replace("\"read\":true", "\"read\":false,\"unknown\":[[[]]]"));
        reject(json.replace(HASH, "content://provider/test"));
        reject(json.replace("{\"page\":9,\"created\":100}",
                "{\"page\":9,\"created\":100},{\"page\":9,\"created\":101}"));
        reject(json.substring(0, json.length() - 3));
        reject(json + "{}");
        reject(new ByteArrayInputStream(new byte[]{'{', '"', (byte) 0xc3, (byte) 0x28, '"', '}', 0}));
    }

    public static void byteLimit() {
        byte[] prefix = "{\"version\":1,\"titles\":[]}".getBytes(StandardCharsets.UTF_8);
        // Extra bytes are semantically harmless whitespace and must still count toward the limit.
        reject(new InputStream() {
            private int index;
            @Override public int read() {
                if (index >= ReadingStateBackup.MAX_BYTES + 1) return -1;
                return index < prefix.length ? prefix[index++] : space();
            }
            private int space() {
                index++;
                return ' ';
            }
        });
    }

    private static void reject(String value) {
        reject(new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static void reject(InputStream input) {
        try {
            ReadingStateBackupJson.read(input);
            throw new AssertionError("Malformed backup was accepted");
        } catch (IOException expected) {
            // Expected failure category; do not rely on platform parser exception messages.
        }
    }
}
