package dev.apigeemap.ui;

import dev.apigeemap.analysis.BundleAnalyzer;
import dev.apigeemap.analysis.Xml;
import dev.apigeemap.protocol.BackendClient;
import org.w3c.dom.Element;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The local series of proxy versions: the {@code vNNN-<subject>/} folders of the versions root of the settings. Only
 * reads files; an unset, invalid or missing versions root is an empty series. {@link #push} hands a version to the
 * backend: its zip as a blob, and its entry in the manifest of the series.
 */
final class VersionSeriesService {

    private static final Pattern FOLDER = Pattern.compile("^v(\\d{1,9})-.*");
    /** The longest {@code base} the backend accepts. */
    private static final int MAX_BASE = 200;
    /** The longest {@code changes} of a version, and the longest document of a series, the backend accepts. */
    private static final int MAX_CHANGES = 50_000;
    private static final int MAX_DOCUMENT = 300_000;

    /**
     * One version folder.
     *
     * @param base    the {@code Based on} line of the header of {@code CHANGES.md}, cut to {@value #MAX_BASE} characters,
     *                empty when there is none
     * @param date    the {@code Date} line of that header, empty when there is none
     * @param changes the whole {@code CHANGES.md}, empty when there is none
     */
    record LocalVersion(String name, int order, String base, String date, String changes, Path folder) {
    }

    private final UiService service;

    VersionSeriesService(UiService service) {
        this.service = service;
    }

    /** The versions of the versions root, ordered by their number. */
    List<LocalVersion> scan() throws IOException {
        Path root = root();
        if (root == null) return List.of();
        List<Path> folders;
        try (Stream<Path> children = Files.list(root)) {
            folders = children.filter(Files::isDirectory).toList();
        }
        List<LocalVersion> versions = new ArrayList<>();
        for (Path folder : folders) {
            String name = folder.getFileName().toString();
            Matcher matcher = FOLDER.matcher(name);
            if (!matcher.matches()) continue;
            String changes = read(folder.resolve("CHANGES.md"));
            versions.add(new LocalVersion(name, Integer.parseInt(matcher.group(1)), cut(header(changes, "Based on"), MAX_BASE),
                    header(changes, "Date"), changes, folder));
        }
        versions.sort(Comparator.comparingInt(LocalVersion::order).thenComparing(LocalVersion::name));
        return versions;
    }

    /**
     * The documents of the series: {@code changelog} and {@code versionsSummary}, each read from the versions root,
     * else from its parent folder; empty when absent.
     */
    Map<String, String> roots() throws IOException {
        Path root = root();
        Map<String, String> documents = new LinkedHashMap<>();
        documents.put("changelog", document(root, "CHANGELOG.md"));
        documents.put("versionsSummary", document(root, "VERSIONS-SUMMARY.md"));
        return documents;
    }

    /** The name the proxy declares in the latest version that can be read, empty when none does. */
    String seriesId() throws IOException {
        for (LocalVersion version : scan().reversed()) {
            Path bundle = version.folder().resolve("apiproxy");
            if (!Files.isDirectory(bundle)) continue;
            try {
                Element descriptor = BundleAnalyzer.descriptor(bundle);
                String name = Xml.attr(descriptor, "name");
                if (name != null) return name;
            } catch (IOException | RuntimeException e) {
                // a version whose descriptor cannot be read does not name the series
            }
        }
        return "";
    }

    /**
     * The blob of one version folder: {@code apiproxy/} and {@code sharedflows/<name>/sharedflowbundle/} as in a
     * snapshot, every byte as on disk. The other files of the folder stay out ({@code CHANGES.md} travels in the
     * manifest).
     */
    byte[] zip(Path versionFolder) throws IOException {
        Map<String, Path> entries = files(versionFolder);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, Path> file : entries.entrySet()) {
                ZipEntry entry = new ZipEntry(file.getKey());
                entry.setLastModifiedTime(Files.getLastModifiedTime(file.getValue()));
                zip.putNextEntry(entry);
                Files.copy(file.getValue(), zip);
                zip.closeEntry();
            }
        }
        if (out.size() > (long) SnapshotService.PART * SnapshotService.MAX_PARTS) {
            throw new UiService.UiException(413, "This version makes a zip of " + out.size() / (1024 * 1024)
                    + " MiB: a version takes " + SnapshotService.PART * SnapshotService.MAX_PARTS / (1024 * 1024)
                    + " MiB at most");
        }
        return out.toByteArray();
    }

    /**
     * What tells two copies of a version apart: a hash of the path and bytes of each file of the blob. Unlike a hash of
     * the zip, it is the same on every platform and whatever the dates of the files.
     */
    String fingerprint(Path versionFolder) throws IOException {
        StringBuilder lines = new StringBuilder();
        for (Map.Entry<String, Path> file : files(versionFolder).entrySet()) {
            lines.append(file.getKey()).append('\n')
                    .append(SnapshotService.sha256(Files.readAllBytes(file.getValue()))).append('\n');
        }
        return SnapshotService.sha256(lines.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** The files of the blob of a version folder by their path inside it, with {@code /}, in the order of the paths. */
    private static Map<String, Path> files(Path versionFolder) throws IOException {
        Map<String, Path> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(versionFolder)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String path = Xml.relativePath(versionFolder, file);
                if (inBlob(path)) files.put(path, file);
            });
        }
        return files;
    }

    private static boolean inBlob(String path) {
        String[] parts = path.split("/", 4);
        if (parts[0].equals("apiproxy")) {
            return parts.length > 1 && SnapshotService.sent(path.substring(parts[0].length() + 1));
        }
        return parts.length == 4 && parts[0].equals("sharedflows") && parts[2].equals("sharedflowbundle")
                && SnapshotService.sent(parts[3]);
    }

    /**
     * Sends a version and lists it in the manifest of the series: {@code {version, size, parts, manifest}},
     * {@code size} being that of the blob the manifest lists and {@code parts} the parts sent, 0 when it already
     * listed a blob of the same content. A manifest changed by another workstation meanwhile is not written over: 409,
     * to be asked again by the user.
     */
    Map<String, Object> push(String version) throws IOException {
        LocalVersion local = scan().stream().filter(v -> v.name().equals(version)).findFirst()
                .orElseThrow(() -> new UiService.UiException(404, "No such version in the versions folder"));
        String series = seriesId();
        if (series.isEmpty()) {
            throw new UiService.UiException(409, "No version declares a proxy name: it names the series, so nothing "
                    + "can be sent without it");
        }
        String fingerprint = fingerprint(local.folder());

        BackendClient backend = service.backend();
        Map<?, ?> current = manifest(backend, series);
        Map<?, ?> listed = versions(current).stream()
                .filter(v -> version.equals(v.get("name")) && fingerprint.equals(v.get("sha256"))
                        && v.get("blob") != null)
                .findFirst().orElse(null);
        Object blob;
        Object size;
        int sent = 0;
        if (listed != null) {
            blob = listed.get("blob");
            size = listed.get("size") instanceof Number n ? n.longValue() : 0;
        } else {
            byte[] bytes = zip(local.folder());
            sent = Math.max(1, (bytes.length + SnapshotService.PART - 1) / SnapshotService.PART);
            blob = putBlob(backend, series, version, bytes, sent);
            size = bytes.length;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", local.name());
        entry.put("order", local.order());
        entry.put("blob", blob);
        entry.put("base", local.base());
        entry.put("size", size);
        entry.put("sha256", fingerprint);
        entry.put("changes", cut(local.changes(), MAX_CHANGES));

        Map<?, ?> written;
        try {
            written = map(backend.call("seriesManifestPut", updated(current, series, entry)));
        } catch (IOException e) {
            // the backend refuses a write made on a manifest that is no longer the one it keeps
            if (!String.valueOf(e.getMessage()).contains("since you read it")) throw failure(e);
            BackendClient.report(e, System.err);
            throw new UiService.UiException(409, "The series changed on the backend meanwhile: refresh and try again");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version", version);
        result.put("size", size);
        result.put("parts", sent);
        result.put("manifest", written.get("manifest"));
        return result;
    }

    /** The manifest of the series on the backend, empty when it has none yet. */
    private static Map<?, ?> manifest(BackendClient backend, String series) {
        try {
            return map(map(backend.call("seriesManifestGet", Map.of("series", series))).get("manifest"));
        } catch (IOException e) {
            if (String.valueOf(e.getMessage()).contains("No such series")) return Map.of();
            throw failure(e);
        }
    }

    /** Sends the zip of a version part after part, as a snapshot goes, and gives the id of the blob it makes. */
    private static Object putBlob(BackendClient backend, String series, String version, byte[] bytes, int parts) {
        int part = SnapshotService.PART;
        String upload = null;
        Map<?, ?> answer = Map.of();
        for (int i = 0; i < parts; i++) {
            Map<String, Object> body = new LinkedHashMap<>();
            if (upload != null) body.put("upload", upload);
            body.put("index", i);
            body.put("parts", parts);
            body.put("data", Base64.getEncoder().encodeToString(
                    Arrays.copyOfRange(bytes, i * part, Math.min(bytes.length, (i + 1) * part))));
            if (i == parts - 1) {
                body.put("series", series);
                body.put("version", version);
                body.put("size", bytes.length);
                body.put("sha256", SnapshotService.sha256(bytes));
            }
            try {
                answer = map(backend.call("seriesBlobPut", body));
            } catch (IOException e) {
                throw failure(e);
            }
            if (upload == null && answer.get("upload") instanceof String started) upload = started;
        }
        Object id = map(answer.get("blob")).get("id");
        if (id == null) throw new UiService.UiException(502, "Unexpected answer from the backend");
        return id;
    }

    /**
     * The write that puts {@code entry} in the manifest read: the other versions as they are, and the documents of the
     * series held here, else those of the manifest.
     */
    private Map<String, Object> updated(Map<?, ?> current, String series, Map<String, Object> entry) throws IOException {
        List<Map<?, ?>> versions = new ArrayList<>(versions(current));
        versions.removeIf(v -> entry.get("name").equals(v.get("name")));
        versions.add(entry);
        versions.sort(Comparator.comparingInt((Map<?, ?> v) -> ((Number) v.get("order")).intValue())
                .thenComparing(v -> String.valueOf(v.get("name"))));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("series", series);
        if (current.get("sha256") instanceof String base) body.put("base", base);
        body.put("versions", versions);
        roots().forEach((name, text) -> {
            Object document = text.isEmpty() ? current.get(name) : cut(text, MAX_DOCUMENT);
            if (document != null) body.put(name, document);
        });
        return body;
    }

    private static List<Map<?, ?>> versions(Map<?, ?> manifest) {
        List<Map<?, ?>> versions = new ArrayList<>();
        if (manifest.get("versions") instanceof List<?> listed) {
            for (Object item : listed) versions.add(map(item));
        }
        return versions;
    }

    private static Map<?, ?> map(Object value) {
        if (value instanceof Map<?, ?> m) return m;
        throw new UiService.UiException(502, "Unexpected answer from the backend");
    }

    private static UiService.UiException failure(IOException e) {
        BackendClient.report(e, System.err);
        return new UiService.UiException(502, String.valueOf(e.getMessage()));
    }

    /** The versions root of the settings, or null when it is not set, not a path or not a folder. */
    private Path root() {
        String configured = service.settings().versionsRoot();
        if (configured.isEmpty()) return null;
        try {
            Path root = Path.of(configured);
            return Files.isDirectory(root) ? root : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static String document(Path root, String name) throws IOException {
        if (root == null) return "";
        if (Files.isRegularFile(root.resolve(name))) return read(root.resolve(name));
        Path parent = root.toAbsolutePath().normalize().getParent();
        return parent == null ? "" : read(parent.resolve(name));
    }

    private static String cut(String text, int max) {
        if (text.length() <= max) return text;
        // not in the middle of a surrogate pair
        return text.substring(0, Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max);
    }

    /** The text of a file, empty when there is none; bytes that are not UTF-8 do not fail the read. */
    private static String read(Path file) throws IOException {
        return Files.isRegularFile(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8) : "";
    }

    /** The value of a {@code - key: value} line above the first section of a {@code CHANGES.md}. */
    private static String header(String changes, String key) {
        String prefix = "- " + key + ":";
        return changes.lines().takeWhile(line -> !line.startsWith("## "))
                .filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length()).trim())
                .findFirst().orElse("");
    }
}
