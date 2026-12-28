package com.liu.liuguild.guild;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.config.GuildSettings;
import com.liu.liuguild.config.Messages;
import com.liu.liuguild.config.Settings;
import com.liu.liuguild.db.GuildRepository;
import com.liu.liuguild.hook.EconomyHook;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GuildCreationFeeTest {
    private final LiuGuild plugin = mock(LiuGuild.class);
    private final Player player = mock(Player.class);
    private final EconomyHook economy = mock(EconomyHook.class);
    private final GuildRepository repo = mock(GuildRepository.class);
    private final GuildSettings guild = new GuildSettings();
    private GuildManager manager;

    @BeforeEach void setup() throws Exception {
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(plugin.economy()).thenReturn(economy);
        when(economy.confirmed(any(), anyDouble(), anyBoolean())).thenReturn(null);
        when(plugin.repo()).thenReturn(repo);
        when(plugin.messages()).thenReturn(mock(Messages.class));
        when(plugin.settings()).thenReturn(new Settings(null, guild, null, null, null, null, null, null, null));
        when(plugin.serverId()).thenReturn("game");
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn("Guest");
        when(player.hasPermission("liuguild.create")).thenReturn(true);
        guild.createCost = 30000;
        when(economy.available()).thenReturn(true);
        when(economy.has(player, 30000)).thenReturn(true);
        when(economy.transferChecked(player, 30000.0, false)).thenReturn(true);
        when(economy.deposit(player, 30000)).thenReturn(true);
        when(repo.nameOrTagTaken(anyString(), anyString(), anyString())).thenReturn(true);
        manager = new GuildManager(plugin);
    }

    @Test void shortReceiptRequestsReviewAndNeverStartsGuildWrite() throws Exception {
        when(economy.transferChecked(player, 30000.0, false)).thenThrow(new IllegalStateException("short"));
        assertFalse(manager.create(player, "LabTest", ""));
        verify(plugin.messages()).send(player, "guild-payment-review");
        verify(plugin, never()).async(any(Runnable.class));
        verifyNoInteractions(repo);
        verify(economy, never()).deposit(any(), anyDouble());
    }

    private void createThenChangePermission(boolean free) {
        when(player.hasPermission("liuguild.create.free")).thenReturn(free);
        assertTrue(manager.create(player, "LabTest", ""));
        ArgumentCaptor<Runnable> sql = ArgumentCaptor.forClass(Runnable.class);
        verify(plugin).async(sql.capture());
        when(player.hasPermission("liuguild.create.free")).thenReturn(!free);
        guild.createCost = 50000;
        sql.getValue().run();
        ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
        verify(plugin).sync(callback.capture());
        callback.getValue().run();
        assertFalse(manager.isInGuild(player.getUniqueId()));
    }

    @Test void gainedExemptionStillReturnsOriginalPayment() throws Exception {
        createThenChangePermission(false);
        verify(economy).transferChecked(player, 30000.0, false);
        verify(economy).deposit(player, 30000);
    }

    @Test void lostExemptionDoesNotCreateMoney() throws Exception {
        createThenChangePermission(true);
        verify(economy, never()).transferChecked(any(), anyDouble(), anyBoolean());
        verify(economy, never()).deposit(any(), anyDouble());
    }

    @Test void broadcastFailureAfterCommitDoesNotTriggerRollback() throws Exception {
        when(repo.nameOrTagTaken(anyString(), anyString(), anyString())).thenReturn(false);
        doThrow(new IllegalStateException("bus down")).when(plugin).broadcastGuildChange(anyString());
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(plugin).async(any(Runnable.class));
        assertTrue(manager.create(player, "LabTest", ""));
        verify(repo).insertGuildWithLeader(any(), any());
        ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
        verify(plugin).sync(callback.capture());
        try (var bukkit = mockStatic(org.bukkit.Bukkit.class)) {
            bukkit.when(org.bukkit.Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            callback.getValue().run();
        }
        assertTrue(manager.isInGuild(player.getUniqueId()));
        verify(economy, never()).deposit(any(), anyDouble());
    }
    @Test void noGuildPublishedBeforeDelayedDebitOrAfterDecline() throws Exception {
        var debit = new java.util.concurrent.CompletableFuture<Boolean>();
        when(economy.confirmed(player, 30000, false)).thenReturn(debit);
        when(player.isOnline()).thenReturn(true);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                .when(plugin).sync(any(Runnable.class));
        assertTrue(manager.create(player, "Pending", ""));
        assertFalse(manager.create(player, "Other", ""));
        assertFalse(manager.isInGuild(player.getUniqueId()));
        debit.complete(false);
        assertFalse(manager.isInGuild(player.getUniqueId()));
        verify(economy).confirmed(player, 30000, false);
        verify(economy, never()).transferChecked(any(), anyDouble(), anyBoolean());
        verify(economy, never()).deposit(any(), anyDouble());
        verifyNoInteractions(repo);
    }

    @Test void confirmedAfterQuitOnlyRefundsOnce() {
        var debit = new java.util.concurrent.CompletableFuture<Boolean>();
        when(economy.confirmed(player, 30000, false)).thenReturn(debit);
        when(economy.confirmed(player, 30000, true)).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(
                new IllegalStateException("unknown")));
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                .when(plugin).sync(any(Runnable.class));
        assertTrue(manager.create(player, "Pending", ""));
        when(player.isOnline()).thenReturn(false);
        debit.complete(true);
        verify(economy).confirmed(player, 30000, true);
        verify(economy, never()).deposit(any(), anyDouble());
        assertFalse(manager.isInGuild(player.getUniqueId()));
    }
}
