package dev.apigeemap.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FolderTraceTest {

    @TempDir
    Path dir;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private PrintStream before;

    @BeforeEach
    void capture() {
        before = FolderTrace.log;
        FolderTrace.log = new PrintStream(out, true, StandardCharsets.UTF_8);
    }

    @AfterEach
    void restore() {
        FolderTrace.log = before;
    }

    private String text() {
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void tellsWhatAFolderIsAndWhereItLives() {
        assertNull(FolderTrace.check("proxies folder", dir.toString()));
        assertTrue(text().contains("folders:   directory"), text());
        assertTrue(text().contains("folders:   volume "), text());
    }

    @Test
    void tellsWhyAPathIsNotAFolder() throws IOException {
        assertEquals("Folder not found", FolderTrace.check("x", dir.resolve("missing/deeper").toString()));
        assertTrue(text().contains("NoSuchFileException"), text());
        assertTrue(text().contains("parent " + dir + " reads"), text());
        Path file = Files.writeString(dir.resolve("a.txt"), "a");
        assertEquals("Not a folder", FolderTrace.check("x", file.toString()));
    }

    @Test
    void spellsOutWhatTheEyeDoesNotSee() {
        assertEquals("\"/aé \" (4 characters, non-ASCII: U+00E9, spaces at an end)", FolderTrace.quoted("/aé "));
        assertEquals("\"/ab\" (3 characters)", FolderTrace.quoted("/ab"));
    }

    @Test
    void walksAndCounts() throws IOException {
        Files.createDirectories(dir.resolve("p/apiproxy"));
        Files.writeString(dir.resolve("p/apiproxy/p.xml"), "<x/>");
        FolderTrace.walk("proxies folder", dir, 6);
        assertTrue(text().contains("3 folder(s), 1 other entr(ies), 0 failure(s)"), text());
    }
}
