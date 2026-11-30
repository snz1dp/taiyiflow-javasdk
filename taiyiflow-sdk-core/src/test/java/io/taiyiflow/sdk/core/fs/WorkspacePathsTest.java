package io.taiyiflow.sdk.core.fs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class WorkspacePathsTest {
    @TempDir
    Path tempDir;

    @Test
    void sessionsAreIsolatedAndEscapesAreRejected() throws Exception {
        Path first = WorkspacePaths.sessionWorkspace(tempDir, "flow", "one");
        Path second = WorkspacePaths.sessionWorkspace(tempDir, "flow", "two");
        assertNotEquals(first, second);
        Files.writeString(first.resolve("file.txt"), "ok");
        assertEquals("ok", Files.readString(WorkspacePaths.resolveExisting(first, "file.txt")));
        assertThrows(SecurityException.class, () -> WorkspacePaths.resolveExisting(first, "../outside"));
    }

    @Test
    void firstWriteIntoFreshWorkspaceWithMissingSubdirectoriesIsAllowed() throws Exception {
        Path workspace = WorkspacePaths.sessionWorkspace(tempDir, "flow", "fresh");
        // .snz1dp/browser does not exist yet: nearest existing ancestor is the workspace root.
        Path resolved = WorkspacePaths.resolveForWrite(workspace, ".snz1dp/browser/shot.png");
        assertTrue(resolved.startsWith(workspace.toRealPath()));
        Files.writeString(resolved, "png");
        assertEquals("png", Files.readString(resolved));
        // Root itself is still not a writable file target.
        assertThrows(Exception.class, () -> WorkspacePaths.resolveForWrite(workspace, "."));
    }

    @Test
    void symbolicLinkEscapeIsRejectedBeforeCreatingDirectories() throws Exception {
        Path workspace = WorkspacePaths.sessionWorkspace(tempDir, "flow", "one");
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Files.createSymbolicLink(workspace.resolve("link"), outside);
        assertThrows(SecurityException.class,
                () -> WorkspacePaths.resolveForWrite(workspace, "link/nested/file.txt"));
        assertFalse(Files.exists(outside.resolve("nested")));
    }
}
