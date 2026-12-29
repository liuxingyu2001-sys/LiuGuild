package com.liu.liuguild.hook;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class SparrowReadyTest {
    public record Manager(Object value) {
        public Object find(UUID id) { return value; }
    }
    public record Legacy(Manager sessionManager) {}
    public record Modern(Manager playerManager) {
        public Manager sessionManager() { throw new AssertionError("不得绕过新会话"); }
    }
    public record OldSession(String state) {}
    public record NewSession(boolean isActive) {}

    private boolean ready(Object sync) throws Exception {
        return SparrowSyncHook.sessionReady(sync, UUID.randomUUID());
    }

    @Test void supportsBothGenerations() throws Exception {
        assertTrue(ready(new Modern(new Manager(new NewSession(true)))));
        assertTrue(ready(new Legacy(new Manager(new OldSession("ACTIVE")))));
        assertFalse(ready(new Legacy(new Manager(new OldSession("JOINING")))));
    }
    @Test void neverFallsThroughWhileSyncing() throws Exception {
        assertFalse(ready(null));
        assertFalse(ready(new Modern(null)));
        assertFalse(ready(new Modern(new Manager(null))));
        assertFalse(ready(new Modern(new Manager(new NewSession(false)))));
        assertThrows(NoSuchMethodException.class, () -> ready(new Modern(new Manager(new Object()))));
    }
}
