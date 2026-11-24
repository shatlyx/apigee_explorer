package dev.apigeemap.ui;

import dev.apigeemap.protocol.BackendClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The files of the Documentation page: any kind of file, tied to no proxy, kept by the backend for the whole team, as
 * the snapshots are ({@link SnapshotService}): every exchange is sealed, and a file goes in parts of
 * {@link SnapshotService#PART} bytes, one exchange each. Paths are relative, with {@code /}.
 *
 * <p>Calls are made only for what the user does: the list when the page first opens or on Refresh, a file the first time
 * it is opened (its bytes are then kept in {@code library/}, next to the history, by SHA-256, so opening it again calls
 * nothing), and each save, upload, move, delete or new folder. The list is kept between two Refresh and follows the
 * changes made here.
 */
final class DocumentationLibrary {

    /** The backend, one operation at a time. */
    interface Remote {
        Object call(String type, Object body) throws IOException;
    }

    /** A file above this size does not open in the editor; it can still be downloaded. */
    static final int MAX_TEXT = 5 * 1024 * 1024;
    /** The largest file that can be added. */
    static final int MAX_UPLOAD = 50 * 1024 * 1024;
    static final int MAX_PATH = 400;
    /** Files kept in {@code library/}, the most recently used. */
    static final int KEPT = 300;

    private final Remote remote;
    private final Path cache;
    /** The entries of the backend as last listed, then changed by what was done here; null until listed. */
    private List<Map<String, Object>> entries;
    private Instant listed;

    DocumentationLibrary(Remote remote, Path cache) {
        this.remote = remote;
        this.cache = cache;
    }

    /** {@code {listed, folders, files: [{id, path, size, modified, sha256, mine, local}]}}, by path. */
    synchronized Map<String, Object> list(boolean refresh) throws IOException {
        if (entries == null || refresh) {
            Map<?, ?> answer = map(call("libraryList", Map.of()));
            List<Map<String, Object>> fresh = new ArrayList<>();
            if (answer.get("documents") instanceof List<?> documents) {
                for (Object document : documents) fresh.add(strings(map(document)));
            }
            entries = fresh;
            listed = Instant.now();
        }
        TreeSet<String> folders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        List<Map<String, Object>> files = new ArrayList<>();
        for (Map<String, Object> entry : entries) {
            String path = String.valueOf(entry.get("path"));
            for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
                folders.add(path.substring(0, slash));
            }
            if (Boolean.TRUE.equals(entry.get("folder"))) {
                folders.add(path);
                continue;
            }
            Map<String, Object> file = new LinkedHashMap<>(entry);
            file.put("local", Files.isRegularFile(cached(String.valueOf(entry.get("sha256")))));
            files.add(file);
        }
        files.sort(Comparator.comparing(f -> String.valueOf(f.get("path")), String.CASE_INSENSITIVE_ORDER));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("listed", listed.toString());
        result.put("folders", new ArrayList<>(folders));
        result.put("files", files);
        return result;
    }

    /**
     * {@code {path, size, modified, text, content, version}}: {@code content} only for a text file, the UTF-8 text;
     * {@code version} is the SHA-256 that a save tells the backend the change was made on.
     */
    synchronized Map<String, Object> read(String path) throws IOException {
        Map<String, Object> entry = file(path);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", entry.get("path"));
        result.put("size", entry.get("size"));
        result.put("modified", entry.get("modified"));
        long size = entry.get("size") instanceof Number n ? n.longValue() : 0;
        // a large file is not fetched only to learn that it cannot be edited
        String text = size > MAX_TEXT ? null : text(bytes(entry));
        result.put("text", text != null);
        if (text != null) result.put("content", text);
        result.put("version", entry.get("sha256"));
        return result;
    }

    /** Writes a text file. {@code base} is the version it was opened with, null for a new file. */
    synchronized Map<String, Object> save(String path, String content, String base) throws IOException {
        if (content == null) throw new IllegalArgumentException("No content to save");
        String checked = path(path);
        if ((base == null || base.isEmpty()) && find(checked).isPresent()) {
            throw new UiService.UiException(409, checked + " already exists");
        }
        return put(checked, content.getBytes(StandardCharsets.UTF_8), base);
    }

    /** Adds a file as it is, whatever its type; an existing one is only replaced when asked. */
    synchronized Map<String, Object> upload(String path, byte[] bytes, boolean replace) throws IOException {
        if (bytes.length > MAX_UPLOAD) {
            throw new UiService.UiException(413, "Files above " + MAX_UPLOAD / 1024 / 1024 + " MB cannot be added");
        }
        String checked = path(path);
        Optional<Map<String, Object>> existing = find(checked);
        if (existing.isPresent() && Boolean.TRUE.equals(existing.get().get("folder"))) {
            throw new UiService.UiException(409, checked + " is a folder");
        }
        if (existing.isPresent() && !replace) throw new UiService.UiException(409, checked + " already exists");
        return put(checked, bytes, existing.map(e -> String.valueOf(e.get("sha256"))).orElse(null));
    }

    /** The bytes of a file, to download. */
    synchronized Download download(String path) throws IOException {
        Map<String, Object> entry = file(path);
        String name = String.valueOf(entry.get("path"));
        return new Download(name.substring(name.lastIndexOf('/') + 1), bytes(entry));
    }

    record Download(String fileName, byte[] bytes) {
    }

    /** Moves or renames a file, or a folder with what it holds. */
    synchronized Map<String, Object> move(String from, String to) throws IOException {
        String source = path(from);
        String target = path(to);
        if (target.startsWith(source + "/")) throw new IllegalArgumentException("A folder cannot move into itself");
        list(false);
        Map<?, ?> answer = map(call("libraryMove", Map.of("from", source, "to", target)));
        for (Map<String, Object> entry : entries) {
            String p = String.valueOf(entry.get("path"));
            if (p.equals(source) || p.startsWith(source + "/")) entry.put("path", target + p.substring(source.length()));
        }
        return Map.of("path", target, "moved", answer.get("moved") instanceof Number n ? n.intValue() : 0);
    }

    /** Deletes a file, or an empty folder, for the whole team. */
    synchronized void delete(String path) throws IOException {
        String checked = path(path);
        list(false);
        call("libraryDelete", Map.of("path", checked));
        entries.removeIf(e -> checked.equals(e.get("path")));
    }

    /** Creates a folder, kept while empty. */
    synchronized Map<String, Object> folder(String path) throws IOException {
        String checked = path(path);
        list(false);
        Map<String, Object> document = strings(map(map(call("libraryFolder", Map.of("path", checked))).get("document")));
        remember(document);
        return Map.of("path", checked);
    }

    /** Sends the bytes in parts; the last one tells the path and the version replaced. */
    private Map<String, Object> put(String path, byte[] bytes, String base) throws IOException {
        list(false);
        int parts = Math.max(1, (bytes.length + SnapshotService.PART - 1) / SnapshotService.PART);
        if (parts > SnapshotService.MAX_PARTS) {
            throw new UiService.UiException(413, "Files above " + MAX_UPLOAD / 1024 / 1024 + " MB cannot be added");
        }
        String sha256 = SnapshotService.sha256(bytes);
        String upload = null;
        Map<?, ?> answer = Map.of();
        for (int i = 0; i < parts; i++) {
            Map<String, Object> body = new LinkedHashMap<>();
            if (upload != null) body.put("upload", upload);
            body.put("index", i);
            body.put("parts", parts);
            body.put("data", Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes, i * SnapshotService.PART,
                    Math.min(bytes.length, (i + 1) * SnapshotService.PART))));
            if (i == parts - 1) {
                body.put("path", path);
                body.put("size", bytes.length);
                body.put("sha256", sha256);
                if (base != null && !base.isEmpty()) body.put("base", base);
            }
            answer = map(call("libraryPut", body));
            if (upload == null && answer.get("upload") instanceof String started) upload = started;
        }
        Map<String, Object> document = strings(map(answer.get("document")));
        keep(sha256, bytes);
        remember(document);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", document.get("path"));
        result.put("size", document.get("size"));
        result.put("modified", document.get("modified"));
        result.put("version", document.get("sha256"));
        return result;
    }

    /** The bytes of a file: from {@code library/}, else from the backend, part after part, checked. */
    private byte[] bytes(Map<String, Object> entry) throws IOException {
        String sha256 = String.valueOf(entry.get("sha256"));
        Path kept = cached(sha256);
        if (Files.isRegularFile(kept)) {
            byte[] bytes = Files.readAllBytes(kept);
            if (SnapshotService.sha256(bytes).equals(sha256)) {
                Files.setLastModifiedTime(kept, FileTime.from(Instant.now()));
                return bytes;
            }
            Files.deleteIfExists(kept);
        }
        String id = String.valueOf(entry.get("id"));
        Map<?, ?> first = map(call("libraryGet", Map.of("id", id, "index", 0)));
        Map<String, Object> document = strings(map(first.get("document")));
        int parts = document.get("parts") instanceof Number n ? n.intValue() : 1;
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        all.writeBytes(Base64.getDecoder().decode(String.valueOf(first.get("data"))));
        for (int i = 1; i < parts; i++) {
            Map<?, ?> part = map(call("libraryGet", Map.of("id", id, "index", i)));
            all.writeBytes(Base64.getDecoder().decode(String.valueOf(part.get("data"))));
        }
        byte[] bytes = all.toByteArray();
        String received = SnapshotService.sha256(bytes);
        if (!received.equals(document.get("sha256"))) {
            throw new UiService.UiException(502, "The file did not arrive whole: try again");
        }
        // changed by another workstation since the list: this version is the one shown
        remember(document);
        keep(received, bytes);
        return bytes;
    }

    private Map<String, Object> file(String path) throws IOException {
        String checked = path(path);
        list(false);
        Map<String, Object> entry = find(checked).orElseThrow(
                () -> new UiService.UiException(404, checked + " is not in the documentation: refresh the list"));
        if (Boolean.TRUE.equals(entry.get("folder"))) throw new UiService.UiException(409, checked + " is a folder");
        return entry;
    }

    private Optional<Map<String, Object>> find(String path) throws IOException {
        list(false);
        return entries.stream().filter(e -> path.equals(e.get("path"))).findFirst();
    }

    /** The list as the backend now describes this entry. */
    private void remember(Map<String, Object> document) {
        if (entries == null) return;
        entries.removeIf(e -> document.get("id").equals(e.get("id")) || document.get("path").equals(e.get("path")));
        entries.add(document);
    }

    private Path cached(String sha256) {
        return cache.resolve(sha256.matches("[0-9a-f]{64}") ? sha256 : "none");
    }

    /** Keeps the bytes of a file, by SHA-256; past {@link #KEPT} files, the least recently used go. */
    private void keep(String sha256, byte[] bytes) {
        try {
            Files.createDirectories(cache);
            Path temp = Files.createTempFile(cache, ".saving-", ".tmp");
            Files.write(temp, bytes);
            Files.move(temp, cached(sha256), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            List<Path> all;
            try (Stream<Path> files = Files.list(cache)) {
                all = files.filter(p -> p.getFileName().toString().matches("[0-9a-f]{64}")).toList();
            }
            if (all.size() <= KEPT) return;
            List<Path> oldest = new ArrayList<>(all);
            oldest.sort(Comparator.comparing(DocumentationLibrary::modified));
            for (Path p : oldest.subList(0, all.size() - KEPT)) Files.deleteIfExists(p);
        } catch (IOException e) {
            // the cache only saves calls
            System.err.println("documentation: cannot keep a file in " + cache + ": " + e.getMessage());
        }
    }

    private static FileTime modified(Path p) {
        try {
            return Files.getLastModifiedTime(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** One operation; a refusal of the backend that the user can act on answers 409, anything else 502. */
    private Object call(String type, Object body) throws IOException {
        try {
            return remote.call(type, body);
        } catch (IOException | RuntimeException e) {
            if (e instanceof UiService.UiException ui) throw ui;
            String message = String.valueOf(e.getMessage()).replaceFirst("^Backend error: ", "");
            if (message.matches(".*(already exists|changed since it was opened|deleted or moved since|is not empty"
                    + "|is a folder|is a file|is not in the documentation|cannot move into itself).*")) {
                throw new UiService.UiException(409, message);
            }
            BackendClient.report(e instanceof IOException io ? io : new IOException(e.getMessage(), e), System.err);
            throw new UiService.UiException(502, message);
        }
    }

    /** A path inside the documentation, as the backend takes it: relative, {@code /}-separated, no empty, . or .. part. */
    static String path(String path) {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("No path given");
        String cleaned = path.replace('\\', '/').strip();
        if (cleaned.startsWith("/") || cleaned.matches("^[A-Za-z]:.*")) {
            throw new IllegalArgumentException("Give a path inside the documentation, not " + path);
        }
        while (cleaned.startsWith("./")) cleaned = cleaned.substring(2);
        while (cleaned.endsWith("/")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        if (cleaned.isEmpty() || cleaned.length() > MAX_PATH) {
            throw new IllegalArgumentException("A path takes 1 to " + MAX_PATH + " characters");
        }
        for (String part : cleaned.split("/", -1)) {
            if (part.equals("..")) throw new IllegalArgumentException("Give a path inside the documentation, not " + path);
            if (part.isEmpty() || part.equals(".") || !part.strip().equals(part)) {
                throw new IllegalArgumentException("Not a valid path: " + path);
            }
            if (part.chars().anyMatch(c -> c < 0x20 || c == 0x7f || "<>:\"|?*".indexOf(c) >= 0)) {
                throw new IllegalArgumentException("A name cannot hold control characters nor < > : \" | ? *: " + path);
            }
        }
        return cleaned;
    }

    /** The bytes as text when they are UTF-8 without NUL characters and not too large, else null. */
    static String text(byte[] bytes) {
        if (bytes.length > MAX_TEXT) return null;
        for (byte b : bytes) if (b == 0) return null;
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static Map<?, ?> map(Object value) {
        if (value instanceof Map<?, ?> m) return m;
        throw new UiService.UiException(502, "Unexpected answer from the backend");
    }

    private static Map<String, Object> strings(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((k, v) -> result.put(String.valueOf(k), v));
        return result;
    }
}
