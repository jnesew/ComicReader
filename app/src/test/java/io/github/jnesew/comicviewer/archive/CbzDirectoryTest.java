package io.github.jnesew.comicviewer.archive;

import io.github.jnesew.comicviewer.util.InputLimits;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class CbzDirectoryTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private ArchiveEntries archive(String... names) throws Exception {
        File file = folder.newFile();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) zip.write(("<ComicInfo><Title>" + name + "</Title></ComicInfo>")
                        .getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return new ArchiveEntries.Platform(new ZipFile(file));
    }

    @Test public void ordersMixedFormatsAndKeepsFirstNestedMetadata() throws Exception {
        try (ArchiveEntries zip = archive("10.JPG", "02.JPEG", "x.png/", "1.png", "__MACOSX/6.jpg",
                "notes/._6.webp", "3.gif", "4.webp", "5.BMP", "notes/CoMiCiNfO.XML", "ComicInfo.xml")) {
            var directory = ComicArchive.scanCbz(zip, null);
            assertEquals(Arrays.asList("1.png", "02.JPEG", "3.gif", "4.webp", "5.BMP", "10.JPG"),
                    directory.pages());
            assertEquals("notes/CoMiCiNfO.XML", ComicInfoParser.parseEntry(zip, directory.metadata()).title);
        }
    }

    @Test public void orderedPagesNeedNoMetadata() throws Exception {
        try (ArchiveEntries zip = archive("1.jpg", "2.jpg", "10.jpg", "NotComicInfo.xml")) {
            var directory = ComicArchive.scanCbz(zip, null);
            assertEquals(Arrays.asList("1.jpg", "2.jpg", "10.jpg"), directory.pages());
            assertNull(directory.metadata());
        }
    }

    @Test public void unsafeTrailingNonPageStillRejectsEntireArchive() throws Exception {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i <= InputLimits.MAX_IDENTIFIER_CODE_POINTS; i++) name.append('x');
        try (ArchiveEntries zip = archive("ComicInfo.xml", "1.jpg", name + ".txt")) {
            InputLimits.LimitExceededException failure = assertThrows(InputLimits.LimitExceededException.class,
                    () -> ComicArchive.scanCbz(zip, null));
            assertEquals(InputLimits.Reason.METADATA_TEXT, failure.reason);
        }
    }
}
