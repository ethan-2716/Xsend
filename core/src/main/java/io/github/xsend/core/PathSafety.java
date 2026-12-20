package io.github.xsend.core;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;

public final class PathSafety {
    private static final String[] RESERVED = {
            "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    };

    private PathSafety() {}

    public static String normalizeRelativePath(String raw) throws XsendException {
        if (raw == null) throw new XsendException("invalid_path", "Missing path");
        String value = raw.replace('\\', '/');
        if (value.isEmpty() || value.length() > 1024) {
            throw new XsendException("invalid_path", "Empty or too long path");
        }
        if (value.startsWith("/") || value.matches("^[A-Za-z]:.*")) {
            throw new XsendException("invalid_path", "Absolute paths are not allowed");
        }
        if (value.endsWith("/")) {
            throw new XsendException("invalid_path", "Directory entries are not accepted");
        }
        String[] parts = value.split("/", -1);
        StringBuilder normalized = new StringBuilder(value.length());
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            validateSegment(part);
            if (i > 0) normalized.append('/');
            normalized.append(part);
        }
        return normalized.toString();
    }

    private static void validateSegment(String part) throws XsendException {
        if (part.isEmpty() || part.equals(".") || part.equals("..")) {
            throw new XsendException("invalid_path", "Invalid path segment");
        }
        if (part.length() > 255) {
            throw new XsendException("invalid_path", "Path segment too long");
        }
        if (part.endsWith(" ") || part.endsWith(".")) {
            throw new XsendException("invalid_path", "Trailing space or dot is not allowed");
        }
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < 0x20 || c == 0x7F || "<>:\"|?*".indexOf(c) >= 0) {
                throw new XsendException("invalid_path", "Illegal character in path");
            }
        }
        String upper = part.toUpperCase(Locale.ROOT);
        int dot = upper.indexOf('.');
        String stem = (dot >= 0 ? upper.substring(0, dot) : upper).trim();
        for (String reserved : RESERVED) {
            if (stem.equals(reserved)) {
                throw new XsendException("invalid_path", "Reserved Windows name: " + part);
            }
        }
    }

    public static Path resolveUnderRoot(Path root, String normalizedRelativePath) throws XsendException {
        try {
            Path realRoot = root.toAbsolutePath().normalize();
            Files.createDirectories(realRoot);
            realRoot = realRoot.toRealPath();
            Path candidate = realRoot.resolve(normalizedRelativePath).normalize();
            if (!candidate.startsWith(realRoot)) {
                throw new XsendException("invalid_path", "Path escapes the receive directory");
            }
            return candidate;
        } catch (XsendException e) {
            throw e;
        } catch (IOException e) {
            throw new XsendException("io_error", "Could not resolve destination", e);
        }
    }

    public static Path prepareDestination(Path root, String normalizedRelativePath) throws XsendException {
        try {
            Path realRoot = root.toAbsolutePath().normalize();
            Files.createDirectories(realRoot);
            realRoot = realRoot.toRealPath();
            Path candidate = realRoot.resolve(normalizedRelativePath).normalize();
            if (!candidate.startsWith(realRoot)) {
                throw new XsendException("invalid_path", "Path escapes the receive directory");
            }
            Path relative = realRoot.relativize(candidate);
            Path current = realRoot;
            int directoryCount = Math.max(0, relative.getNameCount() - 1);
            for (int i = 0; i < directoryCount; i++) {
                current = current.resolve(relative.getName(i));
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                        throw new XsendException("invalid_path", "Invalid destination directory");
                    }
                    if (!current.toRealPath().startsWith(realRoot)) {
                        throw new XsendException("invalid_path", "Symlink escape is not allowed");
                    }
                } else {
                    Files.createDirectory(current);
                }
            }
            if (!current.toRealPath().startsWith(realRoot)) {
                throw new XsendException("invalid_path", "Symlink escape is not allowed");
            }
            return candidate;
        } catch (XsendException e) {
            throw e;
        } catch (IOException e) {
            throw new XsendException("io_error", "Could not prepare destination", e);
        }
    }

    public static Path uniqueDestination(Path root, String normalizedRelativePath) throws XsendException {
        Path candidate = prepareDestination(root, normalizedRelativePath);
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return candidate;
        Path parent = candidate.getParent();
        String fileName = candidate.getFileName().toString();
        String stem = fileName;
        String extension = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            stem = fileName.substring(0, dot);
            extension = fileName.substring(dot);
        }
        for (int i = 1; i < 10_000; i++) {
            String nextName = stem + " (" + i + ")" + extension;
            Path next = parent.resolve(nextName);
            if (!Files.exists(next, LinkOption.NOFOLLOW_LINKS)) return next;
        }
        throw new XsendException("io_error", "Could not choose a unique destination name");
    }

    public static String toRelativePortablePath(Path root, Path file) throws XsendException {
        try {
            return root.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize())
                    .toString().replace('\\', '/');
        } catch (RuntimeException e) {
            throw new XsendException("invalid_path", "Destination is outside the receive directory", e);
        }
    }
}
