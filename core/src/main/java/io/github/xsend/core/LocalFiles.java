package io.github.xsend.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class LocalFiles {
    private LocalFiles() {}

    public static List<SourceFile> fromPaths(List<Path> selections) throws XsendException {
        Map<String, LocalSourceFile> files = new LinkedHashMap<>();
        if (selections != null) {
            for (Path selection : selections) {
                if (selection == null) continue;
                addSelection(selection.toAbsolutePath().normalize(), files);
            }
        }
        if (files.isEmpty()) {
            throw new XsendException("no_files", "No readable files were selected");
        }
        return new ArrayList<SourceFile>(files.values());
    }

    private static void addSelection(Path selection, Map<String, LocalSourceFile> files) throws XsendException {
        try {
            if (!Files.exists(selection)) return;
            if (Files.isSymbolicLink(selection)) return;
            if (Files.isRegularFile(selection)) {
                String name = selection.getFileName() == null ? "file" : selection.getFileName().toString();
                addFile(files, uniqueRelative(files, name), selection);
                return;
            }
            if (!Files.isDirectory(selection)) return;
            String rootName = selection.getFileName() == null ? "files" : selection.getFileName().toString();
            Files.walkFileTree(selection, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isRegularFile() || attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path relative = selection.relativize(file);
                    String portable = (rootName + "/" + relative.toString().replace('\\', '/'));
                    try {
                        String normalized = PathSafety.normalizeRelativePath(portable);
                        String target = uniqueRelative(files, normalized);
                        addFile(files, target, file);
                    } catch (XsendException e) {
                        throw new IOException(e.getMessage(), e);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (XsendException e) {
            throw e;
        } catch (IOException e) {
            if (e.getCause() instanceof XsendException) {
                throw (XsendException) e.getCause();
            }
            throw new XsendException("io_error", "Could not read selection: " + selection, e);
        }
    }

    private static void addFile(Map<String, LocalSourceFile> files, String relativePath, Path path)
            throws XsendException {
        String normalized = PathSafety.normalizeRelativePath(relativePath);
        try {
            long size = Files.size(path);
            files.put(normalized, new LocalSourceFile(path, normalized, size));
        } catch (IOException e) {
            throw new XsendException("io_error", "Could not stat file: " + path, e);
        }
    }

    private static String uniqueRelative(Map<String, LocalSourceFile> files, String relativePath) throws XsendException {
        String normalized = PathSafety.normalizeRelativePath(relativePath);
        if (!files.containsKey(normalized)) return normalized;
        String directory = "";
        String name = normalized;
        int slash = normalized.lastIndexOf('/');
        if (slash >= 0) {
            directory = normalized.substring(0, slash + 1);
            name = normalized.substring(slash + 1);
        }
        String stem = name;
        String extension = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            stem = name.substring(0, dot);
            extension = name.substring(dot);
        }
        for (int i = 1; i < 10_000; i++) {
            String candidate = directory + stem + " (" + i + ")" + extension;
            if (!files.containsKey(candidate)) return candidate;
        }
        throw new XsendException("invalid_path", "Could not make a unique relative path");
    }

    private static final class LocalSourceFile implements SourceFile {
        private final Path path;
        private final String relativePath;
        private final String id;
        private final long size;

        private LocalSourceFile(Path path, String relativePath, long size) {
            this.path = path;
            this.relativePath = relativePath;
            this.size = size;
            this.id = CryptoUtil.sha256Hex((relativePath + "\n" + size).getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0, 32);
        }

        @Override public String getId() { return id; }
        @Override public String getRelativePath() { return relativePath; }
        @Override public long getSize() { return size; }
        @Override public InputStream open() throws IOException { return Files.newInputStream(path); }
        @Override public String toString() { return relativePath; }
    }
}
