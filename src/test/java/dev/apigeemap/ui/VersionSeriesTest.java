package dev.apigeemap.ui;

import com.sun.net.httpserver.HttpServer;
import dev.apigeemap.protocol.Envelope;
import dev.apigeemap.protocol.Json;
import dev.apigeemap.protocol.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void comparesTwoLocalVersionsFileByFile() throws IOException {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/CHANGES.md"), "# v001\n");
        write(root.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\">\n<Old/>\n</APIProxy>\n");
        write(root.resolve("v001-a/apiproxy/policies/gone.xml"), "<Gone/>\n");
        write(root.resolve("v001-a/apiproxy/same.xml"), "<Same/>\n");
        write(root.resolve("v001-a/notes.txt"), "not part of the version\n");
        write(root.resolve("v002-b/CHANGES.md"), "# v002\n");
        write(root.resolve("v002-b/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\">\n<New/>\n</APIProxy>\n");
        write(root.resolve("v002-b/apiproxy/same.xml"), "<Same/>\n");
        write(root.resolve("v002-b/sharedflows/sf-log/sharedflowbundle/sf-log.xml"), "<SharedFlowBundle/>\n");

        String diff = service(root.toString()).diff("v001-a", "v002-b");

        assertEquals(List.of("diff --git a/CHANGES.md b/CHANGES.md",
                        "diff --git a/apiproxy/oauth.xml b/apiproxy/oauth.xml",
                        "diff --git a/apiproxy/policies/gone.xml b/apiproxy/policies/gone.xml",
                        "diff --git a/sharedflows/sf-log/sharedflowbundle/sf-log.xml"
                                + " b/sharedflows/sf-log/sharedflowbundle/sf-log.xml"),
                diff.lines().filter(line -> line.startsWith("diff --git ")).toList());
        assertTrue(diff.contains("\n-<Old/>\n+<New/>\n"), diff);
        assertTrue(diff.contains("+++ /dev/null\n@@ -1 +0,0 @@\n-<Gone/>\n"), diff);
        assertTrue(diff.contains("--- /dev/null\n+++ b/sharedflows/sf-log/sharedflowbundle/sf-log.xml\n"), diff);
        assertTrue(diff.contains("\n+<SharedFlowBundle/>\n"), diff);
    }

    @Test
    void findsNoDifferenceBetweenIdenticalVersions() throws IOException {
        Path root = tmp.resolve("versions");
        for (String version : List.of("v001-a", "v002-b")) {
            write(root.resolve(version + "/CHANGES.md"), "# same\n");
            write(root.resolve(version + "/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>\n");
        }
        write(root.resolve("v002-b/scratch.txt"), "not part of the version\n");

        assertEquals("", service(root.toString()).diff("v001-a", "v002-b"));
    }

    @Test
    void namesBinaryFilesThatDifferWithoutShowingThem() throws IOException {
        Path root = tmp.resolve("versions");
        Path a = root.resolve("v001-a/apiproxy/resources/java");
        Path b = root.resolve("v002-b/apiproxy/resources/java");
        Files.createDirectories(a);
        Files.createDirectories(b);
        Files.write(a.resolve("lib.jar"), new byte[]{'P', 'K', 0, 1});
        Files.write(b.resolve("lib.jar"), new byte[]{'P', 'K', 0, 2});
        // no NUL, but not UTF-8 either
        Files.write(b.resolve("latin.txt"), new byte[]{'a', (byte) 0xe9, '\n'});

        assertEquals("""
                diff --git a/apiproxy/resources/java/latin.txt b/apiproxy/resources/java/latin.txt
                Binary files a/apiproxy/resources/java/latin.txt and b/apiproxy/resources/java/latin.txt differ
                diff --git a/apiproxy/resources/java/lib.jar b/apiproxy/resources/java/lib.jar
                Binary files a/apiproxy/resources/java/lib.jar and b/apiproxy/resources/java/lib.jar differ
                """, service(root.toString()).diff("v001-a", "v002-b"));
    }

    @Test
    void comparesOnlyVersionsHeldHere() throws IOException {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        VersionSeriesService service = service(root.toString());

        for (String[] pair : new String[][]{{"v001-a", "v009-missing"}, {"v009-missing", "v001-a"}}) {
            UiService.UiException refused = assertThrows(UiService.UiException.class,
                    () -> service.diff(pair[0], pair[1]));
            assertEquals(404, refused.status);
            assertTrue(refused.getMessage().contains("v009-missing"), refused.getMessage());
        }
        assertEquals(404, assertThrows(UiService.UiException.class, () -> service.diff(null, "v001-a")).status);
    }

    @Test
    void zipsAVersionByteForByte() throws IOException {
        Path folder = tmp.resolve("versions/v001-a");
        Map<String, byte[]> expected = new LinkedHashMap<>();
        expected.put("apiproxy/oauth.xml", bytes("<APIProxy name=\"oauth\"/>\n"));
        expected.put("apiproxy/resources/java/lib.jar", new byte[]{0, 1, '\r', '\n', (byte) 0xff});
        expected.put("apiproxy/resources/node/node_modules/a/index.js", bytes("a\n"));
        expected.put("sharedflows/sf-log/sharedflowbundle/sf-log.xml", bytes("<SharedFlowBundle name=\"sf-log\"/>\n"));
        for (Map.Entry<String, byte[]> file : expected.entrySet()) {
            Path path = folder.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.write(path, file.getValue());
            Files.setLastModifiedTime(path, FileTime.from(Instant.parse("2026-12-01T10:00:00Z")));
        }
        for (String left : List.of("CHANGES.md", "apiproxy.txt", ".DS_Store", "apiproxy/.DS_Store", "apiproxy/tests/target/report.html",
                "sharedflows/sf-log/sharedflowbundle/node_modules/x.js", "sharedflows/sf-log/notes.txt",
                "scratch/notes.txt")) {
            write(folder.resolve(left), "not sent");
        }
        VersionSeriesService service = service(tmp.resolve("versions").toString());

        byte[] zip = service.zip(folder);

        List<String> names = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                names.add(entry.getName());
                assertArrayEquals(expected.get(entry.getName()), in.readAllBytes(), entry.getName());
                assertEquals(Instant.parse("2026-12-01T10:00:00Z"), entry.getLastModifiedTime().toInstant());
            }
        }
        assertEquals(List.copyOf(expected.keySet()), names);
        assertArrayEquals(zip, service.zip(folder), "the same files make the same zip");
        // read back like the zip of a snapshot
        assertEquals(List.of("apiproxy", "sharedflows/sf-log"),
                List.copyOf(SnapshotService.unzip(zip).keySet()));
    }

    @Test
    void fingerprintsTheContentWhateverTheDates() throws IOException {
        Path mac = tmp.resolve("mac/v001-a");
        Path windows = tmp.resolve("windows/v001-a");
        for (Path folder : List.of(mac, windows)) {
            write(folder.resolve("apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>\n");
            write(folder.resolve("sharedflows/sf-log/sharedflowbundle/sf-log.xml"), "<SharedFlowBundle/>\n");
        }
        write(windows.resolve("CHANGES.md"), "not in the blob");
        Files.setLastModifiedTime(windows.resolve("apiproxy/oauth.xml"),
                FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));
        VersionSeriesService service = service(tmp.resolve("mac").toString());

        assertFalse(Arrays.equals(service.zip(mac), service.zip(windows)), "the dates make the zips differ");
        String expected = "apiproxy/oauth.xml\n" + SnapshotService.sha256(bytes("<APIProxy name=\"oauth\"/>\n")) + "\n"
                + "sharedflows/sf-log/sharedflowbundle/sf-log.xml\n"
                + SnapshotService.sha256(bytes("<SharedFlowBundle/>\n")) + "\n";
        assertEquals(SnapshotService.sha256(bytes(expected)), service.fingerprint(mac));
        assertEquals(service.fingerprint(mac), service.fingerprint(windows));
        write(windows.resolve("apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>\r\n");
        assertFalse(service.fingerprint(mac).equals(service.fingerprint(windows)), "a line ending counts");
    }

    @Test
    void refusesAVersionTooLargeToSend() throws IOException {
        Path folder = tmp.resolve("versions/v001-a");
        byte[] random = new byte[SnapshotService.PART * SnapshotService.MAX_PARTS + 1];
        new Random(7).nextBytes(random);
        Files.createDirectories(folder.resolve("apiproxy"));
        Files.write(folder.resolve("apiproxy/big.bin"), random);
        VersionSeriesService service = service(tmp.resolve("versions").toString());

        assertEquals(413, assertThrows(UiService.UiException.class, () -> service.zip(folder)).status);
    }

    @Test
    void pushesAVersionInPartsAndListsItInTheManifest() throws Exception {
        Path root = tmp.resolve("versions");
        write(root.resolve("CHANGELOG.md"), "# Changelog\n");
        write(root.resolve("v002-b/CHANGES.md"), "- Based on: v001\n");
        write(root.resolve("v002-b/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        byte[] jar = new byte[SnapshotService.PART + 100];
        new Random(7).nextBytes(jar);
        Files.write(root.resolve("v002-b/apiproxy/lib.jar"), jar);
        manifest = new LinkedHashMap<>(Map.of("series", "oauth", "sha256", "s0", "versionsSummary", "theirs",
                "versions", List.of(Map.of("name", "v001-a", "order", 1))));
        VersionSeriesService service = pushing(root);
        byte[] zip = service.zip(root.resolve("v002-b"));

        Map<String, Object> pushed = service.push("v002-b");

        assertEquals(List.of("seriesManifestGet", "seriesBlobPut", "seriesBlobPut", "seriesManifestPut"), types);
        assertEquals("v002-b", pushed.get("version"));
        assertEquals(zip.length, pushed.get("size"));
        assertEquals(2, pushed.get("parts"));
        assertArrayEquals(zip, uploaded.toByteArray());
        assertEquals("oauth", blobEnd.get("series"));
        assertEquals("v002-b", blobEnd.get("version"));
        assertEquals(SnapshotService.sha256(zip), blobEnd.get("sha256"));
        assertEquals("s0", manifestPut.get("base"));
        assertEquals("# Changelog\n", manifestPut.get("changelog"));
        assertEquals("theirs", manifestPut.get("versionsSummary"), "a document not held here is left as it is");
        List<?> versions = (List<?>) manifestPut.get("versions");
        assertEquals("v001-a", ((Map<?, ?>) versions.get(0)).get("name"));
        Map<?, ?> entry = (Map<?, ?>) versions.get(1);
        assertEquals("v002-b", entry.get("name"));
        assertEquals("v001", entry.get("base"));
        assertEquals("- Based on: v001\n", entry.get("changes"));
        assertEquals(service.fingerprint(root.resolve("v002-b")), entry.get("sha256"));
        assertEquals("u1", entry.get("blob"));
        assertEquals((double) zip.length, entry.get("size"));

        types.clear();
        Files.setLastModifiedTime(root.resolve("v002-b/apiproxy/oauth.xml"), FileTime.from(Instant.EPOCH));
        Map<String, Object> again = service.push("v002-b");
        assertEquals(0, again.get("parts"));
        assertEquals((long) zip.length, again.get("size"));
        assertEquals(List.of("seriesManifestGet", "seriesManifestPut"), types, "the backend has this content");
        List<?> rewritten = (List<?>) manifestPut.get("versions");
        assertEquals(2, rewritten.size());
        assertEquals("u1", ((Map<?, ?>) rewritten.get(1)).get("blob"));
    }

    @Test
    void doesNotWriteOverAManifestThatChanged() throws Exception {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        VersionSeriesService service = pushing(root);
        stale = 1;

        UiService.UiException refused = assertThrows(UiService.UiException.class, () -> service.push("v001-a"));

        assertEquals(409, refused.status);
        assertTrue(refused.getMessage().contains("refresh and try again"), refused.getMessage());
        assertEquals(List.of("seriesManifestGet", "seriesBlobPut", "seriesManifestPut"), types);
    }

    @Test
    void pushesNothingItCannotName() throws Exception {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/apiproxy/broken.xml"), "<not xml");
        VersionSeriesService service = pushing(root);

        assertEquals(404, assertThrows(UiService.UiException.class, () -> service.push("v009-none")).status);
        assertEquals(409, assertThrows(UiService.UiException.class, () -> service.push("v001-a")).status);
        assertTrue(types.isEmpty());
    }

    @Test
    void listsEachVersionWithItsStateInOneCall() throws Exception {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        write(root.resolve("v002-b/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        write(root.resolve("v003-c/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        VersionSeriesService service = pushing(root);
        manifest = new LinkedHashMap<>(Map.of("series", "oauth", "changelog", "# C\n", "versions", List.of(
                Map.of("name", "v000-theirs", "order", 0, "base", "none", "size", 12, "changes", "theirs",
                        "sha256", "a".repeat(64)),
                Map.of("name", "v001-a", "order", 1, "size", 34, "sha256", service.fingerprint(root.resolve("v001-a"))),
                Map.of("name", "v002-b", "order", 2, "sha256", "b".repeat(64)))));

        Map<String, Object> listed = service.list();

        assertEquals(List.of("seriesManifestGet"), types);
        assertEquals("oauth", listed.get("series"));
        assertEquals("# C\n", listed.get("changelog"));
        assertEquals("", listed.get("versionsSummary"));
        List<?> versions = (List<?>) listed.get("versions");
        assertEquals(List.of("v000-theirs remoteOnly", "v001-a same", "v002-b differs", "v003-c localOnly"),
                versions.stream().map(v -> ((Map<?, ?>) v).get("name") + " " + ((Map<?, ?>) v).get("state")).toList());
        assertEquals("theirs", ((Map<?, ?>) versions.get(0)).get("changes"));
        assertEquals(12L, ((Map<?, ?>) versions.get(0)).get("size"));

        manifest = null;
        for (Object v : (List<?>) service.list().get("versions")) {
            assertEquals("localOnly", ((Map<?, ?>) v).get("state"));
        }
    }

    @Test
    void pullsAPushedVersionByteForByteIntoAFreshFolder() throws Exception {
        Path mine = tmp.resolve("mine");
        Path theirs = tmp.resolve("theirs");
        Files.createDirectories(theirs);
        write(theirs.resolve("CHANGELOG.md"), "their own\n");
        write(mine.resolve("CHANGELOG.md"), "# Changelog\n");
        write(mine.resolve("v016-y/CHANGES.md"), "# v016\n- Based on: v015\n");
        write(mine.resolve("v016-y/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>\n");
        write(mine.resolve("v016-y/sharedflows/sf-log/sharedflowbundle/sf-log.xml"), "<SharedFlowBundle/>\r\nx\n");
        byte[] jar = new byte[SnapshotService.PART + 100];
        new Random(7).nextBytes(jar);
        Files.write(mine.resolve("v016-y/apiproxy/lib.jar"), jar);
        FileTime time = FileTime.from(Instant.parse("2026-12-01T10:00:00Z"));
        Files.setLastModifiedTime(mine.resolve("v016-y/apiproxy/oauth.xml"), time);
        pushing(mine).push("v016-y");
        VersionSeriesService other = workstation(theirs);
        types.clear();

        assertEquals(List.of("v016-y"), other.pull(List.of("v016-y")));

        assertEquals(List.of("seriesList", "seriesManifestGet", "seriesBlobGet", "seriesBlobGet"), types);
        for (String file : List.of("CHANGES.md", "apiproxy/oauth.xml", "apiproxy/lib.jar",
                "sharedflows/sf-log/sharedflowbundle/sf-log.xml")) {
            assertArrayEquals(Files.readAllBytes(mine.resolve("v016-y").resolve(file)),
                    Files.readAllBytes(theirs.resolve("v016-y").resolve(file)), file);
        }
        assertEquals(time, Files.getLastModifiedTime(theirs.resolve("v016-y/apiproxy/oauth.xml")));
        assertEquals("their own\n", Files.readString(theirs.resolve("CHANGELOG.md")));
        assertFalse(Files.exists(theirs.resolve("VERSIONS-SUMMARY.md")));
        assertEquals(List.of("CHANGELOG.md", "v016-y"), names(theirs));

        types.clear();
        Map<?, ?> listed = (Map<?, ?>) ((List<?>) other.list().get("versions")).getFirst();
        assertEquals("same", listed.get("state"));
        assertEquals(List.of("seriesManifestGet"), types, "the pulled version names the series");

        // over a local copy: the files of the blob follow it, the others stay
        write(theirs.resolve("v016-y/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        write(theirs.resolve("v016-y/apiproxy/policies/extra.xml"), "<x/>");
        write(theirs.resolve("v016-y/notes.txt"), "mine");
        other.pull(List.of("v016-y"));
        assertEquals("<APIProxy name=\"oauth\"/>\n", Files.readString(theirs.resolve("v016-y/apiproxy/oauth.xml")));
        assertFalse(Files.exists(theirs.resolve("v016-y/apiproxy/policies")));
        assertEquals("mine", Files.readString(theirs.resolve("v016-y/notes.txt")));
    }

    @Test
    void writesNothingOfABlobThatDidNotArriveWhole() throws Exception {
        Path mine = tmp.resolve("mine");
        Path theirs = tmp.resolve("theirs");
        Files.createDirectories(theirs);
        write(mine.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        pushing(mine).push("v001-a");
        VersionSeriesService other = workstation(theirs);
        tampered = true;

        UiService.UiException refused = assertThrows(UiService.UiException.class,
                () -> other.pull(List.of("v001-a")));

        assertEquals(502, refused.status);
        assertTrue(refused.getMessage().contains("v001-a"), refused.getMessage());
        assertEquals(List.of(), names(theirs));
    }

    @Test
    void pullsNothingItCannotFetchOrPlace() throws Exception {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        VersionSeriesService service = pushing(root);
        manifest = new LinkedHashMap<>(Map.of("series", "oauth", "versions", List.of(
                Map.of("name", "v002-b", "order", 2),
                Map.of("name", "v003-/../../out", "order", 3, "blob", "u1"))));

        assertEquals(409, assertThrows(UiService.UiException.class, () -> service.pull(List.of("v002-b"))).status);
        assertEquals(404, assertThrows(UiService.UiException.class, () -> service.pull(List.of("v009-none"))).status);
        assertEquals(422, assertThrows(UiService.UiException.class,
                () -> service.pull(List.of("v003-/../../out"))).status);
        assertFalse(types.contains("seriesBlobGet"));
        assertEquals(List.of("v001-a"), names(root));
    }

    @Test
    void writesOverANameThatDiffersByCaseOnlyWhenAcknowledged() throws Exception {
        Path mine = tmp.resolve("mine");
        Path theirs = tmp.resolve("theirs");
        write(mine.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        write(theirs.resolve("v001-A/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\" revision=\"mine\"/>");
        pushing(mine).push("v001-a");
        VersionSeriesService other = workstation(theirs);

        UiService.UiException refused = assertThrows(UiService.UiException.class,
                () -> other.pull(List.of("v001-a")));

        assertEquals(409, refused.status);
        assertTrue(refused.getMessage().contains("v001-A"), refused.getMessage());
        assertEquals(List.of("v001-A"), names(theirs));
        assertEquals("<APIProxy name=\"oauth\" revision=\"mine\"/>",
                Files.readString(theirs.resolve("v001-A/apiproxy/oauth.xml")));
        assertEquals(List.of("v001-a"), other.pull(List.of("v001-a"), List.of("v001-a")));
    }

    @Test
    void namesTheVersionWhenWhatArrivedCannotBeRead() throws Exception {
        Path mine = tmp.resolve("mine");
        Path theirs = tmp.resolve("theirs");
        Files.createDirectories(theirs);
        write(mine.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        pushing(mine).push("v001-a");
        VersionSeriesService other = workstation(theirs);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("stray.txt"));
            zip.closeEntry();
        }
        uploaded.reset();
        uploaded.writeBytes(bytes.toByteArray());
        blobEnd = Map.of("sha256", SnapshotService.sha256(bytes.toByteArray()));

        UiService.UiException refused = assertThrows(UiService.UiException.class,
                () -> other.pull(List.of("v001-a")));

        assertEquals(422, refused.status);
        assertTrue(refused.getMessage().contains("v001-a"), refused.getMessage());
        assertFalse(refused.getMessage().contains("snapshot"), refused.getMessage());
        assertEquals(List.of(), names(theirs));
    }

    @Test
    void refusesANameNoFolderCanTake() throws Exception {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        VersionSeriesService service = pushing(root);
        for (String bad : List.of("*", "?", "\"", "<", ">", "|")) {
            String name = "v002-b" + bad;
            manifest = new LinkedHashMap<>(Map.of("series", "oauth", "versions", List.of(
                    Map.of("name", name, "order", 2, "blob", "u1"))));
            types.clear();

            UiService.UiException refused = assertThrows(UiService.UiException.class,
                    () -> service.pull(List.of(name)), name);

            assertEquals(422, refused.status, name);
            assertEquals(List.of("seriesManifestGet"), types, name);
        }
        assertEquals(List.of("v001-a"), names(root));
    }

    @Test
    void deletesAVersionInOneCall() throws Exception {
        Path root = tmp.resolve("versions");
        write(root.resolve("v001-a/apiproxy/oauth.xml"), "<APIProxy name=\"oauth\"/>");
        VersionSeriesService service = pushing(root);

        Map<String, Object> manifestAfter = service.delete("v001-a");

        assertEquals(List.of("seriesDelete"), types);
        assertEquals("oauth", manifestAfter.get("series"));
        assertEquals(List.of(), manifestAfter.get("versions"));
        assertTrue(Files.exists(root.resolve("v001-a")), "the local folder stays");
    }

    private static List<String> names(Path folder) throws IOException {
        try (var children = Files.list(folder)) {
            return children.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private final KeyPair keys = Keys.generate();
    private final List<String> types = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream uploaded = new ByteArrayOutputStream();
    private Map<?, ?> blobEnd;
    private Map<?, ?> manifestPut;
    private Map<String, Object> manifest;
    /** Manifest writes still to refuse, as if another workstation had written first. */
    private int stale;
    /** Whether the blob comes back with a byte changed. */
    private boolean tampered;
    private HttpServer backend;

    @AfterEach
    void stop() {
        if (backend != null) backend.stop(0);
    }

    /** A workstation talking to a backend that keeps one series, without its checks. */
    private VersionSeriesService pushing(Path root) throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/v1/exchange", exchange -> {
            try (exchange) {
                Envelope.Opened opened = Envelope.open(keys.getPrivate(), Keys.keyId(keys.getPublic()),
                        exchange.getRequestBody().readAllBytes());
                Map<?, ?> request = (Map<?, ?>) Json.parse(new String(opened.plaintext(), StandardCharsets.UTF_8));
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("id", request.get("id"));
                answer((String) request.get("type"), (Map<?, ?>) request.get("body"), reply);
                byte[] sealed = opened.exchange().sealResponse(Json.write(reply).getBytes(StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, sealed.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sealed);
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        backend.start();
        return workstation(root);
    }

    /** Another workstation of the same backend, with its own versions folder. */
    private VersionSeriesService workstation(Path root) throws IOException {
        Path settings = tmp.resolve("settings.json");
        Settings.fromJson(Map.of("versionsRoot", root.toString())).save(settings);
        Path config = tmp.resolve("backend.properties");
        Files.writeString(config, "url=http://127.0.0.1:" + backend.getAddress().getPort() + "\npublicKey="
                + Keys.encode(keys.getPublic()) + "\n");
        UiService ui = new UiService(settings, tmp.resolve("history"), config);
        ui.setToken("t");
        return new VersionSeriesService(ui);
    }

    private void answer(String type, Map<?, ?> body, Map<String, Object> reply) {
        types.add(type);
        String failure = null;
        Object answer = null;
        switch (type) {
            case "seriesManifestGet" -> {
                if (manifest == null) failure = "No such series: it may have been deleted";
                else answer = Map.of("manifest", manifest);
            }
            case "seriesBlobPut" -> {
                uploaded.writeBytes(Base64.getDecoder().decode((String) body.get("data")));
                if (body.get("sha256") == null) answer = Map.of("upload", "u1");
                else {
                    blobEnd = body;
                    answer = Map.of("blob", Map.of("id", "u1"));
                }
            }
            case "seriesManifestPut" -> {
                manifestPut = body;
                if (stale > 0) {
                    stale--;
                    manifest = new LinkedHashMap<>(Map.of("series", "oauth", "sha256", "other",
                            "versions", List.of(Map.of("name", "v000-theirs", "order", 0))));
                    failure = "The series changed since you read it: get it again";
                } else {
                    Map<String, Object> written = new LinkedHashMap<>();
                    body.forEach((k, v) -> written.put((String) k, v));
                    written.put("sha256", "next");
                    manifest = written;
                    answer = Map.of("manifest", written);
                }
            }
            case "seriesList" -> answer = Map.of("series", List.of(Map.of("series", "oauth")));
            case "seriesBlobGet" -> {
                byte[] all = uploaded.toByteArray();
                int index = ((Number) body.get("index")).intValue();
                byte[] part = Arrays.copyOfRange(all, index * SnapshotService.PART,
                        Math.min(all.length, (index + 1) * SnapshotService.PART));
                if (tampered) part[part.length / 2] ^= 1;
                answer = Map.of("blob", Map.of("id", body.get("id"), "size", all.length, "sha256", blobEnd.get("sha256"),
                        "parts", (all.length + SnapshotService.PART - 1) / SnapshotService.PART),
                        "index", index, "data", Base64.getEncoder().encodeToString(part));
            }
            case "seriesDelete" -> answer = Map.of("deleted", body.get("version"),
                    "manifest", Map.of("series", body.get("series"), "versions", List.of()));
            default -> throw new IllegalStateException(type);
        }
        reply.put("ok", failure == null);
        if (failure == null) reply.put("body", answer);
        else {
            reply.put("status", 422);
            reply.put("error", failure);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
