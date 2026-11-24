package dev.apigeemap.ui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two workstations sharing the documentation through a backend kept in memory, as the real one answers. */
class DocumentationLibraryTest {

    @TempDir
    Path tmp;

    private final FakeBackend backend = new FakeBackend();

    private DocumentationLibrary workstation(String name) {
        return new DocumentationLibrary(backend::call, tmp.resolve(name + "/library"));
    }

    private static List<?> paths(Map<String, Object> listing) {
        return ((List<?>) listing.get("files")).stream().map(f -> ((Map<?, ?>) f).get("path")).toList();
    }

    @Test
    void sharesFilesBetweenWorkstations() throws IOException {
        DocumentationLibrary alice = workstation("alice");
        DocumentationLibrary bob = workstation("bob");
        alice.save("guides/setup.md", "# Setup\n", null);
        byte[] image = new byte[SnapshotService.PART + 10];
        new Random(1).nextBytes(image);
        alice.upload("images/flow.png", image, false);

        assertEquals(List.of("guides/setup.md", "images/flow.png"), paths(bob.list(false)));
        assertEquals(List.of("guides", "images"), bob.list(false).get("folders"));
        assertEquals("# Setup\n", bob.read("guides/setup.md").get("content"));
        assertArrayEquals(image, bob.download("images/flow.png").bytes());
        assertEquals("flow.png", bob.download("images/flow.png").fileName());
        assertEquals(false, bob.read("images/flow.png").get("text"));
        assertNull(bob.read("images/flow.png").get("content"));
    }

    @Test
    void callsOnlyForWhatTheUserDoes() throws IOException {
        DocumentationLibrary alice = workstation("alice");
        alice.save("a.md", "a", null);
        DocumentationLibrary bob = workstation("bob");
        backend.types.clear();
        bob.list(false);
        bob.list(false);
        bob.read("a.md");
        bob.read("a.md");
        bob.download("a.md");
        assertEquals(List.of("libraryList", "libraryGet"), backend.types, "listed once, fetched once");

        backend.types.clear();
        alice.save("b.md", "b", null);
        assertEquals(List.of("libraryPut"), backend.types, "alice's list follows her own save");
        // what bob sees only changes when he asks again
        assertEquals(List.of("a.md"), paths(bob.list(false)));
        assertEquals(List.of("a.md", "b.md"), paths(bob.list(true)));
        assertEquals(true, ((Map<?, ?>) ((List<?>) bob.list(false).get("files")).get(0)).get("local"));
    }

    @Test
    void refusesAChangeMadeOnAnOlderVersion() throws IOException {
        DocumentationLibrary alice = workstation("alice");
        DocumentationLibrary bob = workstation("bob");
        alice.save("notes.md", "one", null);
        String seenByBob = (String) bob.read("notes.md").get("version");
        String seenByAlice = (String) alice.read("notes.md").get("version");
        alice.save("notes.md", "two", seenByAlice);

        UiService.UiException stale = assertThrows(UiService.UiException.class, () -> bob.save("notes.md", "lost", seenByBob));
        assertEquals(409, stale.status);
        assertTrue(stale.getMessage().contains("changed since it was opened"), stale.getMessage());
        bob.list(true);
        assertEquals("two", bob.read("notes.md").get("content"));
        // a new file where one exists is refused without asking the backend
        backend.types.clear();
        assertEquals(409, assertThrows(UiService.UiException.class, () -> bob.save("notes.md", "x", null)).status);
        assertEquals(List.of(), backend.types);
    }

    @Test
    void movesDeletesAndKeepsFolders() throws IOException {
        DocumentationLibrary alice = workstation("alice");
        alice.save("a/one.md", "1", null);
        alice.save("a/sub/two.md", "2", null);
        alice.move("a", "c");
        assertEquals(List.of("c/one.md", "c/sub/two.md"), paths(alice.list(false)));
        assertEquals(List.of("c/one.md", "c/sub/two.md"), paths(workstation("bob").list(false)));
        alice.folder("empty");
        assertEquals(List.of("c", "c/sub", "empty"), alice.list(false).get("folders"));
        assertEquals(409, assertThrows(UiService.UiException.class, () -> alice.delete("c")).status);
        alice.delete("c/one.md");
        alice.delete("empty");
        assertEquals(List.of("c/sub/two.md"), paths(alice.list(true)));
        assertEquals(List.of("c", "c/sub"), alice.list(false).get("folders"));
    }

    @Test
    void refusesPathsOutOfTheDocumentationWithoutACall() {
        DocumentationLibrary alice = workstation("alice");
        for (String path : List.of("../x", "a/../../x", "/etc/hosts", "C:/Windows/win.ini", "..\\x", "", " ", "a//b", "a/./b")) {
            assertThrows(IllegalArgumentException.class, () -> alice.read(path), path);
        }
        assertEquals(List.of(), backend.types);
        assertEquals("a/b.md", DocumentationLibrary.path("./a/b.md/"));
    }

    /** The library operations of the backend, kept in memory: same requests, same answers, same refusals. */
    static final class FakeBackend {
        final List<String> types = new ArrayList<>();
        private final Map<String, Map<String, Object>> entries = new LinkedHashMap<>();
        private final Map<String, byte[]> blobs = new LinkedHashMap<>();
        private final Map<String, ByteArrayOutputStream> uploads = new LinkedHashMap<>();

        synchronized Object call(String type, Object body) throws IOException {
            types.add(type);
            Map<?, ?> request = (Map<?, ?>) body;
            switch (type) {
                case "libraryList" -> {
                    return Map.of("documents", new ArrayList<>(entries.values()));
                }
                case "libraryPut" -> {
                    String upload = request.get("upload") == null ? UUID.randomUUID().toString() : (String) request.get("upload");
                    uploads.computeIfAbsent(upload, u -> new ByteArrayOutputStream())
                            .writeBytes(Base64.getDecoder().decode((String) request.get("data")));
                    int index = ((Number) request.get("index")).intValue();
                    if (index < ((Number) request.get("parts")).intValue() - 1) return Map.of("upload", upload);
                    byte[] bytes = uploads.remove(upload).toByteArray();
                    String path = (String) request.get("path");
                    Map<String, Object> existing = byPath(path);
                    Object base = request.get("base");
                    if (base == null && existing != null) throw new IOException("Backend error: " + path + " already exists");
                    if (base != null && existing == null) throw new IOException("Backend error: " + path + " was deleted or moved since it was opened");
                    if (existing != null && !base.equals(existing.get("sha256"))) {
                        throw new IOException("Backend error: " + path + " changed since it was opened: open it again to see the changes");
                    }
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("id", existing == null ? UUID.randomUUID().toString() : existing.get("id"));
                    meta.put("path", path);
                    meta.put("size", bytes.length);
                    meta.put("sha256", SnapshotService.sha256(bytes));
                    meta.put("parts", Math.max(1, (bytes.length + SnapshotService.PART - 1) / SnapshotService.PART));
                    meta.put("modified", "2026-11-24T10:00:00Z");
                    meta.put("mine", true);
                    entries.put((String) meta.get("id"), meta);
                    blobs.put((String) meta.get("id"), bytes);
                    return Map.of("document", meta);
                }
                case "libraryGet" -> {
                    String id = (String) request.get("id");
                    int index = ((Number) request.get("index")).intValue();
                    byte[] bytes = blobs.get(id);
                    int from = index * SnapshotService.PART;
                    byte[] part = java.util.Arrays.copyOfRange(bytes, from, Math.min(bytes.length, from + SnapshotService.PART));
                    return Map.of("document", entries.get(id), "index", index, "data", Base64.getEncoder().encodeToString(part));
                }
                case "libraryMove" -> {
                    String from = (String) request.get("from");
                    String to = (String) request.get("to");
                    int moved = 0;
                    for (Map<String, Object> e : entries.values()) {
                        String p = (String) e.get("path");
                        if (p.equals(from) || p.startsWith(from + "/")) {
                            e.put("path", to + p.substring(from.length()));
                            moved++;
                        }
                    }
                    return Map.of("path", to, "moved", moved);
                }
                case "libraryDelete" -> {
                    String path = (String) request.get("path");
                    if (entries.values().stream().anyMatch(e -> ((String) e.get("path")).startsWith(path + "/"))) {
                        throw new IOException("Backend error: " + path + " is not empty");
                    }
                    Map<String, Object> e = byPath(path);
                    if (e == null) throw new IOException("Backend error: " + path + " is not in the documentation");
                    entries.remove((String) e.get("id"));
                    return Map.of("deleted", path);
                }
                case "libraryFolder" -> {
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("id", UUID.randomUUID().toString());
                    meta.put("path", request.get("path"));
                    meta.put("folder", true);
                    entries.put((String) meta.get("id"), meta);
                    return Map.of("document", meta);
                }
                default -> throw new IOException("Backend error: Unknown operation: " + type);
            }
        }

        private Map<String, Object> byPath(String path) {
            return entries.values().stream().filter(e -> path.equals(e.get("path"))).findFirst().orElse(null);
        }
    }
}
