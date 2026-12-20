package io.github.xsend.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PathSafetyTest {
    @TempDir Path tempDir;

    @Test
    void normalizesBackslashesAndKeepsUnicode() throws Exception {
        assertEquals("相册/2026/视频 1.mp4", PathSafety.normalizeRelativePath("相册\\2026\\视频 1.mp4"));
    }

    @Test
    void rejectsTraversalAndAbsolutePaths() {
        for (String path : new String[]{"../x", "a/../b", "/etc/passwd", "C:/Windows/x", "C:\\Windows\\x", "a//b", "a/./b", "a/"}) {
            assertThrows(XsendException.class, () -> PathSafety.normalizeRelativePath(path), path);
        }
    }

    @Test
    void rejectsWindowsReservedAndIllegalNames() {
        for (String path : new String[]{"CON", "folder/nul.txt", "COM1.bin", "CONIN$.txt", "CON .txt", "a./b", "folder/trailing /b", "a:b", "a?b", "a\u0000b"}) {
            assertThrows(XsendException.class, () -> PathSafety.normalizeRelativePath(path), path);
        }
    }

    @Test
    void destinationNeverOverwrites() throws Exception {
        Path root = tempDir.resolve("receive");
        Files.createDirectories(root);
        Files.writeString(root.resolve("video.mp4"), "one");
        Path next = PathSafety.uniqueDestination(root, "video.mp4");
        assertEquals("video (1).mp4", next.getFileName().toString());
        Files.writeString(next, "two");
        assertEquals("video (2).mp4", PathSafety.uniqueDestination(root, "video.mp4").getFileName().toString());
    }

    @Test
    void nestedPathStaysUnderRoot() throws Exception {
        Path root = tempDir.resolve("receive");
        Path target = PathSafety.uniqueDestination(root, "album/2026/picture.jpg");
        assertEquals(root.toRealPath().resolve("album/2026/picture.jpg").normalize(), target.toAbsolutePath().normalize());
    }
}
