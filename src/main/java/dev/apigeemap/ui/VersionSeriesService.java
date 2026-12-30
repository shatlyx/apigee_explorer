package dev.apigeemap.ui;

import dev.apigeemap.analysis.Xml;
import dev.apigeemap.history.Diffs;
import dev.apigeemap.protocol.BackendClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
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
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The local series of proxy versions: the {@code vNNN-<subject>/} folders of the versions root of the settings. Only
 * an unset, invalid or missing versions root is an empty series. {@link #push} hands a version to the backend: its zip
 * as a blob, and its entry in the manifest of the series. {@link #list} compares the two sides, {@link #pull} writes
 * chosen versions of the backend into the versions root and {@link #delete} removes one from the backend.
 * {@link #diff} compares two versions held here.
 */
final class VersionSeriesService {

    private static final Pattern FOLDER = Pattern.compile("^v(\\d{1,9})-.*");
    /** A safe series name: the backend's own rule, and never a directory shorthand. */
    private static final Pattern SERIES = Pattern.compile("^[A-Za-z0-9._-]+$");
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

    /** The versions of a series (a subfolder of the versions root), ordered by their number. */
    List<LocalVersion> scan(String series) throws IOException {
        Path root = root(series);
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
     * The documents of a series: {@code changelog} and {@code versionsSummary}, each read from the series folder,
     * else from the versions root (its parent); empty when absent.
     */
    Map<String, String> roots(String series) throws IOException {
        Path root = root(series);
        Map<String, String> documents = new LinkedHashMap<>();
        documents.put("changelog", document(root, "CHANGELOG.md"));
        documents.put("versionsSummary", document(root, "VERSIONS-SUMMARY.md"));
        return documents;
    }

    /** The series held here: the subfolders of the versions root with a safe name that hold at least one version. */
    List<String> seriesNames() throws IOException {
        Path parent = versionsRoot();
        if (parent == null) return List.of();
        List<String> names = new ArrayList<>();
        try (Stream<Path> children = Files.list(parent)) {
            for (Path child : children.filter(Files::isDirectory).toList()) {
                String name = child.getFileName().toString();
                if (!SERIES.matcher(name).matches() || name.equals(".") || name.equals("..")) continue;
                try (Stream<Path> inside = Files.list(child)) {
                    if (inside.filter(Files::isDirectory)
                            .anyMatch(f -> FOLDER.matcher(f.getFileName().toString()).matches())) {
                        names.add(name);
                    }
                }
            }
        }
        names.sort(Comparator.naturalOrder());
        return names;
    }

    /** The number of version folders sitting directly in the versions root, outside any series subfolder. */
    private int looseVersions() throws IOException {
        Path parent = versionsRoot();
        if (parent == null) return 0;
        try (Stream<Path> children = Files.list(parent)) {
            return (int) children.filter(Files::isDirectory)
                    .filter(f -> FOLDER.matcher(f.getFileName().toString()).matches()).count();
        }
    }

    /**
     * The proxies to choose from: {@code {series: [{name, local, remote}], loose}}, the alpha-sorted union of the
     * series held here and those the backend keeps, and the count of version folders left directly in the versions
     * root (a hint that they belong in a proxy subfolder).
     */
    Map<String, Object> seriesList() throws IOException {
        List<String> local = seriesNames();
        Set<String> remote = new TreeSet<>();
        try {
            if (map(service.backend().call("seriesList", Map.of())).get("series") instanceof List<?> all) {
                for (Object item : all) remote.add(String.valueOf(map(item).get("series")));
            }
        } catch (IOException e) {
            throw failure(e);
        }
        Set<String> names = new TreeSet<>(local);
        names.addAll(remote);
        List<Map<String, Object>> series = new ArrayList<>();
        for (String name : names) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("local", local.contains(name));
            row.put("remote", remote.contains(name));
            series.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("series", series);
        result.put("loose", looseVersions());
        return result;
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

    /**
     * The differences from version {@code a} to version {@code b}, both held here, as the text of a git unified diff:
     * the files of their blobs and {@code CHANGES.md}. A file that is not text is only named. Empty when there is no
     * difference. Nothing is asked of the backend.
     */
    String diff(String series, String a, String b) throws IOException {
        List<LocalVersion> versions = scan(series);
        Map<String, Path> before = compared(held(versions, a).folder());
        Map<String, Path> after = compared(held(versions, b).folder());
        Set<String> paths = new TreeSet<>(before.keySet());
        paths.addAll(after.keySet());

        StringBuilder diff = new StringBuilder();
        for (String path : paths) {
            byte[] old = before.containsKey(path) ? Files.readAllBytes(before.get(path)) : null;
            byte[] now = after.containsKey(path) ? Files.readAllBytes(after.get(path)) : null;
            // Arrays.equals takes a missing file for one that differs, even from an empty one
            if (Arrays.equals(old, now)) continue;
            diff.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
            String oldText = utf8(old);
            String nowText = utf8(now);
            if (old != null && oldText == null || now != null && nowText == null) {
                diff.append("Binary files a/").append(path).append(" and b/").append(path).append(" differ\n");
            } else {
                diff.append(Diffs.unified(path, oldText, nowText));
            }
        }
        return diff.toString();
    }

    private static LocalVersion held(List<LocalVersion> versions, String name) {
        return versions.stream().filter(v -> v.name().equals(name)).findFirst()
                .orElseThrow(() -> new UiService.UiException(404, "No such version in the versions folder: " + name));
    }

    /** What {@link #diff} compares of a version folder: the files of its blob, and the text that travels beside it. */
    private static Map<String, Path> compared(Path versionFolder) throws IOException {
        Map<String, Path> files = files(versionFolder);
        Path changes = versionFolder.resolve("CHANGES.md");
        if (Files.isRegularFile(changes)) files.put("CHANGES.md", changes);
        return files;
    }

    /** The bytes as text, or null when there are none or they are those of a binary file. */
    private static String utf8(byte[] bytes) {
        if (bytes == null) return null;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return text.indexOf('\0') < 0 ? text : null;
        } catch (CharacterCodingException e) {
            return null;
        }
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

    /** {@link #push(String, String, boolean)} that replaces no copy differing from the one held here. */
    Map<String, Object> push(String series, String version) throws IOException {
        return push(series, version, false);
    }

    /**
     * Sends a version and lists it in the manifest of the series: {@code {version, size, parts, manifest}},
     * {@code size} being that of the blob the manifest lists and {@code parts} the parts sent, 0 when it already
     * listed a blob of the same content. A manifest changed by another workstation meanwhile is not written over: 409,
     * to be asked again by the user. Nor is a copy of the version that differs replaced without {@code overwrite}:
     * 409, before anything is sent.
     */
    Map<String, Object> push(String series, String version, boolean overwrite) throws IOException {
        LocalVersion local = scan(series).stream().filter(v -> v.name().equals(version)).findFirst()
                .orElseThrow(() -> new UiService.UiException(404, "No such version in the versions folder"));
        String fingerprint = fingerprint(local.folder());

        BackendClient backend = service.backend();
        Map<?, ?> current = manifest(backend, series);
        if (!overwrite && versions(current).stream()
                .anyMatch(v -> version.equals(v.get("name")) && !fingerprint.equals(v.get("sha256")))) {
            throw new UiService.UiException(409, version
                    + " differs on the backend: refresh and confirm that the copy there can be replaced");
        }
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

    /**
     * The versions held here and those of the manifest, by their number: {@code {series, versions: [{name, order,
     * base, state, size, changes}], changelog, versionsSummary}}. {@code state} is {@code localOnly},
     * {@code remoteOnly}, {@code same} or {@code differs}; {@code size} is that of the blob the manifest lists, 0 when
     * there is none.
     */
    Map<String, Object> list(String series) throws IOException {
        List<LocalVersion> local = scan(series);
        BackendClient backend = service.backend();
        Map<?, ?> current = manifest(backend, series);
        Map<String, Map<?, ?>> remote = new LinkedHashMap<>();
        for (Map<?, ?> entry : versions(current)) remote.put(String.valueOf(entry.get("name")), entry);

        List<Map<String, Object>> versions = new ArrayList<>();
        for (LocalVersion version : local) {
            Map<?, ?> entry = remote.remove(version.name());
            String state = entry == null ? "localOnly"
                    : fingerprint(version.folder()).equals(entry.get("sha256")) ? "same" : "differs";
            versions.add(row(version.name(), version.order(), version.base(), state,
                    entry == null ? null : entry.get("size"), version.changes()));
        }
        remote.forEach((name, entry) -> versions.add(row(name, entry.get("order"), entry.get("base"), "remoteOnly",
                entry.get("size"), entry.get("changes"))));
        versions.sort(Comparator.comparingInt((Map<String, Object> v) -> (Integer) v.get("order"))
                .thenComparing(v -> (String) v.get("name")));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("series", series);
        result.put("versions", versions);
        result.put("changelog", text(current.get("changelog")));
        result.put("versionsSummary", text(current.get("versionsSummary")));
        return result;
    }

    /**
     * Writes chosen versions of the backend into the versions root and gives their names. Each one is fetched and
     * checked whole before anything of it is written. Over a version held here, the files a blob carries become those
     * of the backend and the others stay. The documents of the versions root are left alone. A folder whose name
     * differs only by case from a chosen version is not written over unless that version is in {@code confirmed}:
     * 409, since a filesystem that ignores case takes both names for one folder.
     */
    List<String> pull(String series, List<String> versions, List<?> confirmed) throws IOException {
        Path root = requireSeriesRoot(series);
        BackendClient backend = service.backend();
        Map<String, Map<?, ?>> listed = new LinkedHashMap<>();
        for (Map<?, ?> entry : versions(manifest(backend, series))) {
            listed.put(String.valueOf(entry.get("name")), entry);
        }
        // all are checked before the first one is fetched
        for (String version : versions) {
            Map<?, ?> entry = listed.get(version);
            if (entry == null) throw new UiService.UiException(404, "No such version on the backend: " + version);
            if (!FOLDER.matcher(version).matches()
                    || version.chars().anyMatch(c -> c < ' ' || "/\\:*?\"<>|".indexOf(c) >= 0)) {
                throw new UiService.UiException(422, "Not the name of a version folder: " + version);
            }
            if (entry.get("blob") == null) {
                throw new UiService.UiException(409, "Only the description of " + version
                        + " is on the backend: its files were never sent");
            }
        }
        List<String> written = new ArrayList<>();
        for (String version : versions) {
            Map<?, ?> entry = listed.get(version);
            byte[] bytes = blob(backend, String.valueOf(entry.get("blob")), version);
            if (!confirmed.contains(version)) keepOtherCase(root, version);
            write(root, version, bytes, text(entry.get("changes")));
            written.add(version);
        }
        return written;
    }

    /** {@link #pull(String, List, List)} with nothing confirmed. */
    List<String> pull(String series, List<String> versions) throws IOException {
        return pull(series, versions, List.of());
    }

    /** Removes a version from the backend, not from here, and gives the manifest left. */
    Map<String, Object> delete(String series, String version) throws IOException {
        requireSeriesName(series);
        BackendClient backend = service.backend();
        Map<?, ?> answer;
        try {
            answer = map(backend.call("seriesDelete", Map.of("series", series, "version", version)));
        } catch (IOException e) {
            throw failure(e);
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        map(answer.get("manifest")).forEach((k, v) -> manifest.put(String.valueOf(k), v));
        return manifest;
    }

    /** Refuses a series name that is not safe to use as a backend key and a folder name. */
    private static String requireSeriesName(String series) {
        if (series == null || !SERIES.matcher(series).matches() || series.equals(".") || series.equals("..")) {
            throw new UiService.UiException(422, "Not the name of a proxy series: " + series);
        }
        return series;
    }

    /** The zip of a version, part after part, checked against the size and hash of its blob. */
    private static byte[] blob(BackendClient backend, String id, String version) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        Map<?, ?> blob = Map.of();
        int parts = 1;
        for (int i = 0; i < parts; i++) {
            Map<?, ?> part;
            try {
                part = map(backend.call("seriesBlobGet", Map.of("id", id, "index", i)));
            } catch (IOException e) {
                throw failure(e);
            }
            if (i == 0) {
                blob = map(part.get("blob"));
                if (blob.get("parts") instanceof Number n) parts = Math.min(n.intValue(), SnapshotService.MAX_PARTS);
            }
            try {
                all.writeBytes(Base64.getDecoder().decode(String.valueOf(part.get("data"))));
            } catch (IllegalArgumentException e) {
                break; // the check below fails
            }
        }
        byte[] bytes = all.toByteArray();
        if (!(blob.get("size") instanceof Number size) || size.longValue() != bytes.length
                || !SnapshotService.sha256(bytes).equals(blob.get("sha256"))) {
            throw new UiService.UiException(502, version + " did not arrive whole, nothing of it was written: "
                    + "try again");
        }
        return bytes;
    }

    private static void keepOtherCase(Path root, String version) throws IOException {
        if (!Files.isDirectory(root)) return;   // a series folder not made yet can hold no twin
        try (Stream<Path> children = Files.list(root)) {
            String other = children.map(child -> child.getFileName().toString())
                    .filter(name -> name.equalsIgnoreCase(version) && !name.equals(version))
                    .findFirst().orElse(null);
            if (other != null) {
                throw new UiService.UiException(409, other + " is already in the versions folder and differs from "
                        + version + " by case only: refresh and confirm that it can be written over");
            }
        }
    }

    /**
     * Writes the bundles of a zip and {@code CHANGES.md} under {@code root/version}. A new folder is made beside and
     * moved into place once complete, so that a failure leaves no part of it.
     */
    private void write(Path root, String version, byte[] bytes, String changes) throws IOException {
        Map<String, SnapshotService.ZipFile> files = new TreeMap<>();
        unzip(version, bytes).forEach((bundle, content) -> content.forEach((path, file) -> {
            String name = bundle + (bundle.startsWith("sharedflows/") ? "/sharedflowbundle/" : "/") + path;
            if (!inBlob(name)) throw new UiService.UiException(422, "Unexpected entry in " + version + ": " + name);
            files.put(name, file);
        }));
        Path folder = root.resolve(version);
        if (Files.exists(folder)) {
            if (!Files.isDirectory(folder)) {
                throw new UiService.UiException(409, version + " is a file in the versions folder");
            }
            removeOthers(folder, files.keySet());
            writeFiles(folder, files, changes);
            return;
        }
        Files.createDirectories(root);   // a series pulled onto a workstation that did not have it yet
        Path staging = Files.createTempDirectory(root, ".pull-");
        try {
            // made by createDirectories rather than as a temporary folder, to have the usual permissions
            Path made = staging.resolve(version);
            Files.createDirectories(made);
            writeFiles(made, files, changes);
            Files.move(made, folder);
        } finally {
            try (Stream<Path> walk = Files.walk(staging)) {
                for (Path left : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(left);
            }
        }
    }

    /** {@link SnapshotService#unzip}, its refusals said of the version. */
    private static Map<String, Map<String, SnapshotService.ZipFile>> unzip(String version, byte[] bytes)
            throws IOException {
        try {
            return SnapshotService.unzip(bytes);
        } catch (UiService.UiException e) {
            throw new UiService.UiException(e.status,
                    version + ": " + e.getMessage().replace("he snapshot", "he version"));
        }
    }

    /** Removes the files a blob would carry that are not among {@code kept}, and the folders this empties. */
    private static void removeOthers(Path folder, Set<String> kept) throws IOException {
        for (Map.Entry<String, Path> file : files(folder).entrySet()) {
            if (kept.contains(file.getKey())) continue;
            Files.delete(file.getValue());
            for (Path dir = file.getValue().getParent(); !dir.equals(folder); dir = dir.getParent()) {
                try (Stream<Path> inside = Files.list(dir)) {
                    if (inside.findAny().isPresent()) break;
                }
                Files.delete(dir);
            }
        }
    }

    private static void writeFiles(Path folder, Map<String, SnapshotService.ZipFile> files, String changes)
            throws IOException {
        for (Map.Entry<String, SnapshotService.ZipFile> file : files.entrySet()) {
            Path path = folder.resolve(file.getKey()).normalize();
            if (!path.startsWith(folder)) throw new IOException("Unsafe path in the version: " + file.getKey());
            Files.createDirectories(path.getParent());
            Files.write(path, file.getValue().bytes());
            if (file.getValue().time() != null) Files.setLastModifiedTime(path, file.getValue().time());
        }
        // a manifest without the text does not empty the one held here
        if (!changes.isEmpty()) Files.writeString(folder.resolve("CHANGES.md"), changes);
    }

    private static Map<String, Object> row(String name, Object order, Object base, String state, Object size,
                                           Object changes) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("order", order instanceof Number n ? n.intValue() : 0);
        row.put("base", text(base));
        row.put("state", state);
        row.put("size", size instanceof Number n ? n.longValue() : 0L);
        row.put("changes", text(changes));
        return row;
    }

    private static String text(Object value) {
        return value instanceof String s ? s : "";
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
        roots(series).forEach((name, text) -> {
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

    /** The versions root of the settings (the parent folder), or null when it is unset, not a path or not a folder. */
    private Path versionsRoot() {
        String configured = service.settings().versionsRoot();
        if (configured.isEmpty()) return null;
        try {
            Path root = Path.of(configured);
            return Files.isDirectory(root) ? root : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /**
     * The folder of a series, {@code versionsRoot/<series>}, or null when the versions root is unset/invalid or that
     * subfolder does not exist. Refuses an unsafe series name (422).
     */
    private Path root(String series) {
        requireSeriesName(series);
        Path parent = versionsRoot();
        if (parent == null) return null;
        Path folder = parent.resolve(series);
        return Files.isDirectory(folder) ? folder : null;
    }

    /** The folder a pull writes into, whether or not it exists yet; the versions root must itself be a folder. */
    private Path requireSeriesRoot(String series) {
        requireSeriesName(series);
        Path parent = versionsRoot();
        if (parent == null) throw new UiService.UiException(409, "Set an existing versions folder in Settings first");
        return parent.resolve(series);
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
