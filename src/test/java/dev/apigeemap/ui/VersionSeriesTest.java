package dev.apigeemap.ui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionSeriesTest {

    @TempDir
    Path tmp;

    private VersionSeriesService service(String versionsRoot) throws IOException {
        Path settings = tmp.resolve("settings.json");
        Settings.fromJson(Map.of("versionsRoot", versionsRoot)).save(settings);
        return new VersionSeriesService(new UiService(settings, tmp.resolve("history"), tmp.resolve("backend.json")));
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    @Test
    void readsTheVersionsOrderedByNumber() throws IOException {
        Path root = tmp.resolve("versions");
        String later = "# v100 - later\n- Date: 2026-12-30\n- Based on: v016 (`v016-y`)\n\n## Why\n- Date: not this one\n";
        write(root.resolve("v100-z/CHANGES.md"), later);
        write(root.resolve("v016-y/CHANGES.md"), "# v016\r\n- Date: 2026-12-29\r\n- Based on: v015\r\n");
        write(root.resolve("v015-x/CHANGES.md"), "# v015\n- Based on: v014 (postponed)\n");
        Files.createDirectories(root.resolve("v017-bare"));
        Files.createDirectories(root.resolve("notes"));
        write(root.resolve("v018-a-file"), "not a folder");

        List<VersionSeriesService.LocalVersion> versions = service(" " + root + " ").scan();

        assertEquals(List.of("v015-x", "v016-y", "v017-bare", "v100-z"),
                versions.stream().map(VersionSeriesService.LocalVersion::name).toList());
        assertEquals(List.of(15, 16, 17, 100), versions.stream().map(VersionSeriesService.LocalVersion::order).toList());
        assertEquals("v014 (postponed)", versions.get(0).base());
        assertEquals("", versions.get(0).date());
        assertEquals("v015", versions.get(1).base());
        assertEquals("2026-12-29", versions.get(1).date());
        assertEquals(root.resolve("v016-y"), versions.get(1).folder());
        assertEquals("", versions.get(2).base());
        assertEquals("", versions.get(2).changes());
        assertEquals("2026-12-30", versions.get(3).date());
        assertEquals("v016 (`v016-y`)", versions.get(3).base());
        assertEquals(later, versions.get(3).changes());
    }

    @Test
    void readsTheRootDocuments() throws IOException {
        Path root = tmp.resolve("versions");
        write(root.resolve("CHANGELOG.md"), "# Changelog\n");

        assertEquals(Map.of("changelog", "# Changelog\n", "versionsSummary", ""), service(root.toString()).roots());

        write(root.resolve("VERSIONS-SUMMARY.md"), "# Summary\n");
        assertEquals("# Summary\n", service(root.toString()).roots().get("versionsSummary"));
    }

    @Test
    void readsTheRootDocumentsBesideTheVersionsFolder() throws IOException {
        Path root = tmp.resolve("project/versions");
        Files.createDirectories(root);
        write(tmp.resolve("project/CHANGELOG.md"), "# Changelog\n");
        write(tmp.resolve("project/VERSIONS-SUMMARY.md"), "# Summary\n");

        assertEquals(Map.of("changelog", "# Changelog\n", "versionsSummary", "# Summary\n"),
                service(root.toString()).roots());

        write(root.resolve("CHANGELOG.md"), "# Own\n");
        assertEquals("# Own\n", service(root.toString()).roots().get("changelog"));
    }

    @Test
    void cutsALongBase() throws IOException {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/CHANGES.md"), "- Based on: " + "x".repeat(250) + "\n");

        assertEquals("x".repeat(200), service(root.toString()).scan().getFirst().base());
    }

    @Test
    void hasNothingWithoutAVersionsFolder() throws IOException {
        write(tmp.resolve("a-file"), "x");
        write(tmp.resolve("CHANGELOG.md"), "not ours");
        for (String root : List.of("", tmp.resolve("missing").toString(), tmp.resolve("a-file").toString(),
                "not\0a path")) {
            VersionSeriesService service = service(root);
            assertTrue(service.scan().isEmpty(), root);
            assertEquals(Map.of("changelog", "", "versionsSummary", ""), service.roots(), root);
            assertEquals("", service.seriesId(), root);
        }
    }

    @Test
    void namesTheSeriesAfterTheDeclaredProxy() throws IOException {
        Path root = tmp.resolve("versions");
        write(root.resolve("v000-old/apiproxy/old.xml"), "<APIProxy name=\"old-name\"/>");
        write(root.resolve("v001-a/apiproxy/other-file-name.xml"), "<APIProxy name=\"oauth-dev_01\"/>");
        write(root.resolve("v002-broken/apiproxy/x.xml"), "<not xml");
        Files.createDirectories(root.resolve("v003-empty"));

        assertEquals("oauth-dev_01", service(root.toString()).seriesId());
    }
}
