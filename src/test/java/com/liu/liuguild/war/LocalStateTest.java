package com.liu.liuguild.war;

import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalStateTest {
    @Test
    void restoresOriginalMovementFoodAndHotbarAfterKit() {
        var player = mock(Player.class);
        var inventory = mock(PlayerInventory.class);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getHeldItemSlot()).thenReturn(7);
        when(player.getTotalExperience()).thenReturn(327);
        when(player.getSaturation()).thenReturn(4.5f);
        when(player.getExhaustion()).thenReturn(1.25f);
        when(player.getWalkSpeed()).thenReturn(0.28f);
        when(player.getFlySpeed()).thenReturn(0.17f);
        when(player.getAllowFlight()).thenReturn(true);
        when(player.isFlying()).thenReturn(true);
        when(player.getAbsorptionAmount()).thenReturn(6.0);
        var state = KitService.LocalState.capture(player);
        state.restore(player);
        verify(inventory).setHeldItemSlot(7);
        verify(player).setTotalExperience(327);
        verify(player).setSaturation(4.5f);
        verify(player).setExhaustion(1.25f);
        verify(player).setWalkSpeed(0.28f);
        verify(player).setFlySpeed(0.17f);
        var order = inOrder(player);
        order.verify(player).setAllowFlight(true);
        order.verify(player).setFlying(true);
        verify(player).setCollidable(false);
        verify(player).setAbsorptionAmount(6.0);
        verify(player).setFallDistance(0f);
    }

    @Test
    void persistedSnapshotDoesNotInventMovementOrFoodState() {
        var player = mock(Player.class);
        var snap = new KitService.Snapshot(null, null, null, null, GameMode.SURVIVAL, 10, 10, 2, 0f, List.of());
        assertNull(snap.local());
        snap.restoreLocal(player);
        verifyNoInteractions(player);
    }
}
