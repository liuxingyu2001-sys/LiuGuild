package com.liu.liuguild.war;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.hook.BattleGate;
import com.liu.liuguild.hook.SparrowSyncHook;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WarRestoreSessionTest {
    @SuppressWarnings("unchecked")
    private static <T> Map<UUID, T> map(WarManager manager, String name) throws Exception {
        var field = WarManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<UUID, T>) field.get(manager);
    }

    @Test
    void quittingDuringSparrowRestoreReturnsGearAndLateCallbackCannotTouchNewSession() throws Exception {
        var plugin = mock(LiuGuild.class, RETURNS_DEEP_STUBS);
        var hook = mock(SparrowSyncHook.class);
        var kits = mock(KitService.class);
        var gate = mock(BattleGate.class);
        when(plugin.battles()).thenReturn(gate);
        when(plugin.sparrow()).thenReturn(hook);
        when(plugin.kits()).thenReturn(kits);
        when(plugin.settings()).thenReturn(new com.liu.liuguild.config.Settings(null, null,
                new com.liu.liuguild.config.WarSettings(), null, null, null, null, null, null));
        when(hook.available()).thenReturn(true);
        doAnswer(call -> { call.<Runnable>getArgument(0).run(); return null; }).when(plugin).sync(any());
        var manager = new WarManager(plugin);
        var id = UUID.randomUUID();
        var player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        when(plugin.player(id)).thenReturn(player);
        var original = mock(KitService.Snapshot.class);
        var next = mock(KitService.Snapshot.class);
        Map<UUID, KitService.Snapshot> snapshots = map(manager, "localSnap");
        snapshots.put(id, original);
        UUID sparrow = UUID.randomUUID();
        map(manager, "sparrowSnap").put(id, sparrow);
        var completion = new CompletableFuture<Boolean>();
        when(hook.restore(id, sparrow)).thenReturn(completion);
        var after = mock(Runnable.class);
        var restore = WarManager.class.getDeclaredMethod("restoreSnapshot", UUID.class, Player.class,
                boolean.class, Runnable.class);
        restore.setAccessible(true);
        restore.invoke(manager, id, player, false, after);
        assertTrue(manager.isCapturing(id));
        assertTrue(manager.isWarRestricted(id));
        assertSame(original, snapshots.get(id));
        manager.onPlayerQuit(player);
        verify(kits).restore(player, original, true);
        assertFalse(snapshots.containsKey(id));
        assertFalse(manager.isCapturing(id));
        when(player.isOnline()).thenReturn(false);
        var replacement = mock(Player.class);
        when(plugin.player(id)).thenReturn(replacement);
        snapshots.put(id, next);
        completion.complete(false);
        verify(hook).unpin(sparrow);
        verifyNoInteractions(after, replacement);
        verify(kits, never()).restore(eq(replacement), any(), anyBoolean());
        assertSame(next, snapshots.get(id));
    }
}
