package com.liu.liuguild.hook;

import org.junit.jupiter.api.Test;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import static org.mockito.Mockito.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class BattleGateTest {
    public record Draft(UUID queued) {
        public String battleStatus(UUID id) {
            return queued.equals(id) ? "BUSY" : "FREE";
        }
    }

    @Test
    void onlyQueuedPlayerIsBlocked() throws ReflectiveOperationException {
        UUID id = UUID.randomUUID();
        Draft peer = new Draft(id);
        assertEquals("BUSY", BattleGate.query(peer, id));
        assertEquals("FREE", BattleGate.query(peer, UUID.randomUUID()));
        assertThrows(NoSuchMethodException.class, () -> BattleGate.query(new Object(), id));
    }

    @Test
    void dispatchRejectsDuplicatesAndRollsBackOnFailure() {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var scheduler = mock(BukkitScheduler.class);
            var plugins = mock(PluginManager.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            var gate = new BattleGate(mock(Plugin.class));
            var id = UUID.randomUUID();
            var stale = gate.reserve(id);
            gate.clear(id);
            assertFalse(stale.claim());
            assertThrows(IllegalStateException.class, () -> gate.dispatch(id, () -> {
                assertTrue(gate.busy(id));
                throw new IllegalStateException("proxy unavailable");
            }));
            assertFalse(gate.busy(id));
            assertTrue(gate.dispatch(id, () -> assertTrue(gate.busy(id))));
            assertFalse(gate.dispatch(id, () -> fail("duplicate")));
            gate.clear(id);
            assertTrue(gate.dispatch(id, () -> assertTrue(gate.busy(id))));
        }
    }
}
