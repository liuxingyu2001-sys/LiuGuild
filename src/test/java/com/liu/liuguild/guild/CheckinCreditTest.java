package com.liu.liuguild.guild;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.config.Messages;
import com.liu.liuguild.db.CheckinLedger;
import com.liu.liuguild.hook.EconomyHook;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CheckinCreditTest {
    private final LiuGuild plugin = mock(LiuGuild.class);
    private final EconomyHook economy = mock(EconomyHook.class);
    private final Player player = mock(Player.class);
    private final Messages messages = mock(Messages.class);
    private final CheckinLedger ledger = mock(CheckinLedger.class);
    private final CheckinLedger.Attempt attempt = new CheckinLedger.Attempt(
            UUID.randomUUID(), "local", UUID.randomUUID(), "guild", 100, 1.25, 4.75);
    private GuildManager manager;

    @BeforeEach void setup() {
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(plugin.economy()).thenReturn(economy);
        when(economy.confirmed(any(), anyDouble(), anyBoolean())).thenReturn(null);
        when(plugin.messages()).thenReturn(messages);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                .when(plugin).async(any(Runnable.class));
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                .when(plugin).sync(any(Runnable.class));
        manager = new GuildManager(plugin);
    }

    @Test void rejectedRewardIsNotReportedAsGiven() throws Exception {
        var paid = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        manager.creditCheckin(player, ledger, attempt, true, paid::set);
        assertFalse(paid.get());
        verify(economy).transferChecked(player, 4.75, true);
        verify(messages).send(player, "checkin-payment-review", "id", attempt.id());
        verifyNoInteractions(ledger);
    }

    @Test void exceptionalRefundRemainsForReview() throws Exception {
        when(economy.transferChecked(player, 1.25, true)).thenThrow(new IllegalStateException("unknown"));
        var paid = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        manager.creditCheckin(player, ledger, attempt, false, paid::set);
        assertFalse(paid.get());
        verify(messages).send(player, "checkin-payment-review", "id", attempt.id());
        verifyNoInteractions(ledger);
    }

    @Test void confirmedRewardMarksOnlyRewardIntent() throws Exception {
        when(economy.transferChecked(player, 4.75, true)).thenReturn(true);
        var paid = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        manager.creditCheckin(player, ledger, attempt, true, paid::set);
        assertTrue(paid.get());
        verify(ledger).finish(attempt, "REWARD_REVIEW", "DONE");
        verifyNoInteractions(messages);
    }
    @Test void delayedDeclineCannotGrantCheckin() throws Exception {
        var debit = new java.util.concurrent.CompletableFuture<Boolean>();
        when(player.isOnline()).thenReturn(true);
        when(economy.confirmed(player, 1.25, false)).thenReturn(debit);
        var proceed = mock(Runnable.class);
        manager.debitCheckin(player, ledger, attempt, proceed);
        verifyNoInteractions(ledger, proceed);
        debit.complete(false);
        verifyNoInteractions(proceed);
        verify(ledger).finish(attempt, "PREPARED", "DECLINED");
        verify(economy, never()).transferChecked(player, 1.25, false);
    }

    @Test void unknownDebitNeverAutomaticallyRefundsOrGrants() throws Exception {
        var debit = new java.util.concurrent.CompletableFuture<Boolean>();
        when(player.isOnline()).thenReturn(true);
        when(economy.confirmed(player, 1.25, false)).thenReturn(debit);
        var proceed = mock(Runnable.class);
        manager.debitCheckin(player, ledger, attempt, proceed);
        debit.completeExceptionally(new IllegalStateException());
        verifyNoInteractions(ledger, proceed);
        verify(messages).send(player, "checkin-payment-review", "id", attempt.id());
        verify(economy, never()).confirmed(player, 1.25, true);
    }

    @Test void successfulCreditWaitsForDatabaseAcknowledgment() throws Exception {
        var credit = new java.util.concurrent.CompletableFuture<Boolean>();
        when(economy.confirmed(player, 4.75, true)).thenReturn(credit);
        var paid = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        manager.creditCheckin(player, ledger, attempt, true, paid::set);
        verifyNoInteractions(ledger);
        assertNull(paid.get());
        credit.complete(true);
        assertTrue(paid.get());
        verify(ledger).finish(attempt, "REWARD_REVIEW", "DONE");
    }
}
