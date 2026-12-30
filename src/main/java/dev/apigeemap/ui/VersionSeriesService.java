package dev.apigeemap.ui;

import dev.apigeemap.analysis.BundleAnalyzer;
import dev.apigeemap.analysis.Xml;
import org.w3c.dom.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The local series of proxy versions: the {@code vNNN-<subject>/} folders of the versions root of the settings. Only
 * reads files; an unset, invalid or missing versions root is an empty series.
 */
final class VersionSeriesService {

    private static final Pattern FOLDER = Pattern.compile("^v(\\d{1,9})-.*");
    /** The longest {@code base} the backend accepts. */
    private static final int MAX_BASE = 200;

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
