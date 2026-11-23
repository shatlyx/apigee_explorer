package dev.apigeemap.ui;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileStore;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Writes to the console how the folders of the settings read: what the path holds, the volume it is on, and while
 * walking, each entry that fails or reads slowly. For folders the app cannot read although the shell can.
 */
final class FolderTrace {

    /** An entry that takes longer than this to read is written out. */
    static final long SLOW_MS = 300;

    /** Where the lines go; tests point it elsewhere. */
    static PrintStream log = System.err;
    private static final AtomicBoolean DESCRIBED = new AtomicBoolean();

    private FolderTrace() {
    }

    /** Null when the folder reads, else why not, as the user should see it. */
    static String check(String label, String path) {
        environment();
        log.println("folders: " + label + ": " + quoted(path));
        Path p;
        try {
            p = Path.of(path);
        } catch (RuntimeException e) {
            log.println("folders:   not a valid path: " + e);
            return "Not a valid path: " + e.getMessage();
        }
        long started = System.nanoTime();
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(p, BasicFileAttributes.class);
        } catch (IOException | RuntimeException e) {
            log.println("folders:   cannot read it (" + millis(started) + " ms): " + describe(e));
            parents(p);
            return e instanceof NoSuchFileException ? "Folder not found" : "Cannot read: " + describe(e);
        }
        log.println("folders:   " + (attributes.isDirectory() ? "directory" : attributes.isSymbolicLink()
                ? "symbolic link" : attributes.isRegularFile() ? "file" : "other") + " (" + millis(started) + " ms)");
        details(p);
        return attributes.isDirectory() ? null : "Not a folder";
    }

    /** Walks the folder as the scan does, writing each entry that fails or reads slowly, then a summary. */
    static void walk(String label, Path root, int depth) {
        log.println("folders: walking " + label + " " + root + " to depth " + depth);
        long started = System.nanoTime();
        long[] counts = new long[3]; // folders, files, failures
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), depth, new SimpleFileVisitor<>() {
                long last = System.nanoTime();

                private void timed(Path path, String what) {
                    long now = System.nanoTime();
                    long ms = (now - last) / 1_000_000;
                    if (ms > SLOW_MS) log.println("folders:   SLOW " + ms + " ms before " + what + " " + path);
                    last = now;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    timed(dir, "folder");
                    counts[0]++;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    timed(file, "entry");
                    counts[1]++;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    timed(file, "failed entry");
                    counts[2]++;
                    log.println("folders:   FAILED " + file + ": " + describe(e));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException e) {
                    if (e != null) {
                        counts[2]++;
                        log.println("folders:   FAILED listing " + dir + ": " + describe(e));
                    }
                    last = System.nanoTime();
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException e) {
            log.println("folders:   walk stopped: " + describe(e));
        }
        log.println("folders:   " + counts[0] + " folder(s), " + counts[1] + " other entr(ies), " + counts[2]
                + " failure(s) in " + millis(started) + " ms");
    }

    static void outcome(String label, String message, long started) {
        log.println("folders: " + label + ": " + message + " (" + millis(started) + " ms)");
    }

    /** The process, once: who reads, with which encoding for file names. */
    private static void environment() {
        if (!DESCRIBED.compareAndSet(false, true)) return;
        log.println("folders: Java " + System.getProperty("java.version") + " in " + System.getProperty("java.home")
                + ", " + System.getProperty("os.name") + " " + System.getProperty("os.version") + " "
                + System.getProperty("os.arch"));
        log.println("folders: user " + System.getProperty("user.name") + ", working directory "
                + System.getProperty("user.dir") + ", file name encoding " + System.getProperty("sun.jnu.encoding")
                + ", native encoding " + System.getProperty("native.encoding") + ", LANG=" + System.getenv("LANG")
                + ", LC_ALL=" + System.getenv("LC_ALL"));
    }

    /** The volume and the real path: a cloud or network volume shows there. */
    private static void details(Path p) {
        long started = System.nanoTime();
        try {
            log.println("folders:   real path " + p.toRealPath() + " (" + millis(started) + " ms)");
        } catch (IOException | RuntimeException e) {
            log.println("folders:   real path unknown (" + millis(started) + " ms): " + describe(e));
        }
        started = System.nanoTime();
        try {
            FileStore store = Files.getFileStore(p);
            log.println("folders:   volume " + store.name() + " (" + store.type() + ")" + (store.isReadOnly()
                    ? ", read only" : "") + " (" + millis(started) + " ms)");
        } catch (IOException | RuntimeException e) {
            log.println("folders:   volume unknown (" + millis(started) + " ms): " + describe(e));
        }
        log.println("folders:   readable " + Files.isReadable(p) + ", executable " + Files.isExecutable(p)
                + ", hidden " + hidden(p));
    }

    /** The closest parent that reads, and how each one up to it fails. */
    private static void parents(Path p) {
        for (Path parent = p.toAbsolutePath().getParent(); parent != null; parent = parent.getParent()) {
            long started = System.nanoTime();
            try {
                Files.readAttributes(parent, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                log.println("folders:   parent " + parent + " reads (" + millis(started) + " ms)");
                details(parent);
                return;
            } catch (IOException | RuntimeException e) {
                log.println("folders:   parent " + parent + " fails (" + millis(started) + " ms): " + describe(e));
            }
        }
    }

    private static String hidden(Path p) {
        try {
            return String.valueOf(Files.isHidden(p));
        } catch (IOException e) {
            return "unknown";
        }
    }

    /** The path between quotes, with its length and every character outside printable ASCII spelled out. */
    static String quoted(String path) {
        StringBuilder odd = new StringBuilder();
        path.codePoints().filter(c -> c < 0x20 || c > 0x7e).distinct()
                .forEach(c -> odd.append(odd.isEmpty() ? "" : " ").append(String.format("U+%04X", c)));
        return "\"" + path + "\" (" + path.length() + " characters" + (odd.isEmpty() ? "" : ", non-ASCII: " + odd)
                + (path.isEmpty() || path.strip().equals(path) ? "" : ", spaces at an end") + ")";
    }

    /** The class of an exception and its message, then those of each cause. */
    static String describe(Throwable e) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (!text.isEmpty()) text.append(" <- ");
            text.append(t.getClass().getName()).append(": ").append(t.getMessage());
        }
        return text.toString();
    }

    private static long millis(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
