package io.taiyiflow.sdk.worker;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.taiyiflow.sdk.RecoveryPolicy;
import io.taiyiflow.sdk.StreamProtocol;
import io.taiyiflow.sdk.TaiyiAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class SessionOwnerStoreTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, String>> ENTRIES = new TypeReference<>() { };

    @Test
    void ignoresAnUnreadableFileUntilTheNextSuccessfulSave(@TempDir Path directory) throws Exception {
        Path stateDir = Files.createDirectories(directory.resolve("state"));
        Path file = stateDir.resolve(SessionOwnerStore.FILE_NAME);
        TaiyiAgent agent = agent(directory);

        for (String content : List.of("not json", "{", "[\"flow-1\"]")) {
            Files.writeString(file, content);
            new SessionOwnerStore(stateDir).restore(agent, "flow-1");
            assertNotEquals(agent.workspaceFor("flow-1", "session-1"), agent.workspaceFor("flow-1", "session-2"), content);
        }

        SessionOwnerStore store = new SessionOwnerStore(stateDir);
        store.save("flow-1", "session-1", "user\0user-a");
        store.save("flow-2", "session-2", "user\0user-b");
        assertEquals(MAPPER.readValue(file.toFile(), ENTRIES), Map.of(
                "flow-1\0session-1", "user\0user-a", "flow-2\0session-2", "user\0user-b"));

        // Only the bindings of the given flow are restored.
        TaiyiAgent restarted = agent(directory);
        new SessionOwnerStore(stateDir).restore(restarted, "flow-1");
        java.nio.file.Path userA = restarted.workspaceFor("flow-1", "session-1");
        assertNotEquals(userA, restarted.workspaceFor("flow-1", "session-2"));
        assertNotEquals(userA, restarted.workspaceFor("flow-1", "session-9"));
        assertNotEquals(userA, restarted.workspaceFor("flow-2", "session-2"));
    }

    @Test
    void keepsTheBindingWhenTheWriteFails(@TempDir Path directory) throws Exception {
        // A regular file in place of the state directory makes every write fail.
        Path blocked = Files.writeString(directory.resolve("state"), "");
        SessionOwnerStore store = new SessionOwnerStore(blocked);

        store.save("flow-1", "session-1", "user\0user-a");
        store.save("flow-1", "session-2", "user\0user-a");

        // The bindings of this run still work.
        TaiyiAgent agent = agent(directory.resolve("workspace"));
        store.restore(agent, "flow-1");
        assertEquals(agent.workspaceFor("flow-1", "session-1"), agent.workspaceFor("flow-1", "session-2"));
        assertEquals("", Files.readString(blocked));
        try (var entries = Files.list(directory)) {
            assertEquals(Set.of("state", "workspace"),
                    entries.map(path -> path.getFileName().toString()).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void skipsBlankSessionIdsAndOwnersWithoutCreatingTheStateDirectory(@TempDir Path directory) throws Exception {
        Path stateDir = directory.resolve("state");
        SessionOwnerStore store = new SessionOwnerStore(stateDir);

        store.save("flow-1", " ", "user\0user-a");
        store.save("flow-1", "session-1", "  ");
        assertFalse(Files.exists(stateDir));

        store.save("flow-1", "session-1", " user\0user-a ");
        assertEquals(Map.of("flow-1\0session-1", "user\0user-a"),
                MAPPER.readValue(stateDir.resolve(SessionOwnerStore.FILE_NAME).toFile(), ENTRIES));
    }

    private static TaiyiAgent agent(Path workspace) {
        return TaiyiAgent.builder()
                .baseUrl("http://127.0.0.1:1")
                .accessToken(() -> "token")
                .flowId("flow-1")
                .workspace(workspace)
                .streamProtocol(StreamProtocol.SSE)
                .recoveryPolicy(RecoveryPolicy.MANUAL)
                .build();
    }
}
