package io.github.rtaylorzfin.dbsnapshot;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;

/**
 * Output that the host user can also write to. In a container the tools run as a different user
 * than the person on the host, and a umask of 022 leaves directories the host user cannot add to
 * (so even deleting or copying into them fails). Everything the tools create is made group
 * writable (directories 2775 with setgid so new entries keep the group, files 664), by an
 * explicit chmod, which a umask does not touch. Anything that cannot be changed (not ours) is left as it is.
 */
final class Perms {
    private static final Set<PosixFilePermission> DIR = PosixFilePermissions.fromString("rwxrwxr-x");
    private static final Set<PosixFilePermission> FILE = PosixFilePermissions.fromString("rw-rw-r--");
    private static final int DIR_MODE = 02775;

    private Perms() {
    }

    /** Like {@link Files#createDirectories}, and the directories it creates (parents too) are opened up. */
    static void createDirectories(Path dir) throws IOException {
        Deque<Path> missing = new ArrayDeque<>();
        for (Path p = dir.toAbsolutePath().normalize(); p != null && !Files.exists(p); p = p.getParent()) {
            missing.push(p);
        }
        Files.createDirectories(dir);
        for (Path p : missing) {
            openDir(p);
        }
    }

    /** Opens up everything under (and including) {@code root}; failures are ignored. */
    static void openUp(Path root) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    openDir(d);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    if (a.isRegularFile()) {
                        try {
                            Files.setPosixFilePermissions(f, FILE);
                        } catch (IOException | UnsupportedOperationException e) {
                            // not ours, or not a POSIX file system: leave it
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            // best effort
        }
    }

    private static void openDir(Path d) {
        try {
            Files.setAttribute(d, "unix:mode", DIR_MODE);   // with setgid
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            try {
                Files.setPosixFilePermissions(d, DIR);
            } catch (IOException | UnsupportedOperationException e2) {
                // not ours, or not a POSIX file system: leave it
            }
        }
    }
}
