package com.liu.liuguild.war;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.config.WarMode;
import com.liu.liuguild.db.GuildRepository;
import com.liu.liuguild.hook.EconomyHook;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WarRewardDeliveryTest {
    private final LiuGuild plugin = mock(LiuGuild.class);
    private final GuildRepository repo = mock(GuildRepository.class);
    private final EconomyHook economy = mock(EconomyHook.class);
    private final OfflinePlayer player = mock(OfflinePlayer.class);
    private final GuildRepository.WarReward row = new GuildRepository.WarReward(
            "war", UUID.randomUUID(), "guild", true, "mode", 10.5, 0, 0);

    @BeforeEach void setup() {
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(plugin.repo()).thenReturn(repo);
        when(plugin.offline(row.player())).thenReturn(player);
        when(plugin.economy()).thenReturn(economy);
        when(economy.confirmed(any(), anyDouble(), anyBoolean())).thenReturn(null);
        when(economy.available()).thenReturn(true);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                .when(plugin).async(any(Runnable.class));
    }

    @Test void shutdownReleasesOnlyLocalUnstartedRows() {
        var local = new WarRewardQueue<GuildRepository.WarReward>();
        var remote = new WarRewardQueue<GuildRepository.WarReward>();
        var second = new GuildRepository.WarReward("war", UUID.randomUUID(), "g", false, "mode", 5, 0, 0);
        assertTrue(local.track(List.of(row, second)));
        assertTrue(remote.track(List.of(second)));
        assertTrue(local.start(row));
        assertEquals(List.of(second), local.close());
        assertFalse(local.start(second));
        assertFalse(local.track(List.of(row)));
        assertTrue(remote.start(second));
        assertTrue(remote.close().isEmpty());
    }

    @Test void rejectionReleasesBeforeOtherEffects() throws Exception {
        new WarRewards(plugin).grantRecovered(row, new WarMode());
        verify(repo).releaseWarReward(row.warId(), row.player());
        verifyNoMoreInteractions(repo);
    }

    @Test void unknownDepositNeverReleases() throws Exception {
        when(economy.transferChecked(player, 10.5, true)).thenThrow(new IllegalStateException("uncertain"));
        new WarRewards(plugin).grantRecovered(row, new WarMode());
        verify(repo).reviewWarReward(row.warId(), row.player());
        verifyNoMoreInteractions(repo);
    }

    @Test void confirmedDepositCompletesOnce() throws Exception {
        when(economy.transferChecked(player, 10.5, true)).thenReturn(true);
        new WarRewards(plugin).grantRecovered(row, new WarMode());
        verify(repo).markWarRewardDone(row.warId(), row.player());
        verifyNoMoreInteractions(repo);
    }

    @Test void missingEconomyDoesNotSuppressIndependentPassReward() throws Exception {
        var pass = mock(com.liu.liuguild.hook.PassHook.class);
        when(plugin.pass()).thenReturn(pass);
        when(pass.available()).thenReturn(true);
        when(economy.available()).thenReturn(false);
        var mixed = new GuildRepository.WarReward("war", row.player(), "g", true, "mode", 10.5, 25, 0);
        new WarRewards(plugin).grantRecovered(mixed, new WarMode());
        verify(pass).addXpChecked(row.player(), "", 25);
        verify(repo).reviewWarReward(row.warId(), row.player());
        verifyNoMoreInteractions(repo);
    }

    @Test void successfulMoneyAndFailedTitleNeverReplayWholeReward() throws Exception {
        var title = mock(com.liu.liuguild.hook.PlayerTitleHook.class);
        when(plugin.playerTitle()).thenReturn(title);
        when(title.available()).thenReturn(true);
        when(economy.transferChecked(player, 10.5, true)).thenReturn(true);
        doThrow(new IllegalStateException("unconfirmed")).when(title).grantChecked(row.player(), 7);
        var mixed = new GuildRepository.WarReward("war", row.player(), "g", true, "mode", 10.5, 0, 7);
        new WarRewards(plugin).grantRecovered(mixed, new WarMode());
        verify(economy).transferChecked(player, 10.5, true);
        verify(repo).reviewWarReward(row.warId(), row.player());
        verifyNoMoreInteractions(repo);
    }
    @Test void asynchronousWarCreditDoesNotReleaseAnUncertainResult() throws Exception {
        var future = new java.util.concurrent.CompletableFuture<Boolean>();
        when(economy.confirmed(player, 10.5, true)).thenReturn(future);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                .when(plugin).sync(any(Runnable.class));
        new WarRewards(plugin).grantRecovered(row, new WarMode());
        verifyNoInteractions(repo);
        future.completeExceptionally(new IllegalStateException("unknown"));
        verify(repo).reviewWarReward(row.warId(), row.player());
        verify(repo, never()).markWarRewardDone(anyString(), any());
        verify(repo, never()).releaseWarReward(anyString(), any());
        verify(economy, never()).transferChecked(player, 10.5, true);
    }
}
