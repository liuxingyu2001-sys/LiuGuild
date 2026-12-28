package com.liu.liuguild.guild;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.db.PaymentLedger;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentServiceTest {
    @Test void ledgerWaitsForConfirmedMoneyAndNeverAppliesUncertainMutation() throws Exception {
        for (String state : java.util.List.of("paid", "declined", "unknown")) {
            try (var construction = mockConstruction(PaymentLedger.class, (ledger, context) -> {
                when(ledger.begin(any())).thenReturn(true);
                when(ledger.move(any(), anyString(), anyString())).thenReturn(true);
                when(ledger.move(any(), anyString(), anyString(), any())).thenReturn(true);
            })) {
                var plugin = mock(LiuGuild.class, RETURNS_DEEP_STUBS);
                var id = UUID.randomUUID();
                var player = mock(Player.class);
                when(player.getUniqueId()).thenReturn(id);
                when(player.isOnline()).thenReturn(true);
                when(plugin.guilds().guildOf(id).id()).thenReturn("guild");
                var debit = new CompletableFuture<Boolean>();
                when(plugin.economy().confirmed(player, 100, false)).thenReturn(debit);
                doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                        .when(plugin).async(any(Runnable.class));
                doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; })
                        .when(plugin).sync(any(Runnable.class));
                var result = new AtomicReference<PaymentService.Result>();
                var mutation = mock(PaymentLedger.Mutation.class);
                var service = new PaymentService(plugin);
                service.submit(player, "guild", "deposit", "MONEY", 100, 90, mutation, result::set);
                var ledger = construction.constructed().get(0);
                assertNull(result.get());
                verify(ledger, never()).move(any(), anyString(), anyString());
                if (state.equals("unknown")) debit.completeExceptionally(new Exception("ambiguous"));
                else debit.complete(state.equals("paid"));
                verify(ledger, times(state.equals("paid") ? 1 : 0))
                        .move(any(), eq("CHARGED"), eq("DONE"), same(mutation));
                assertEquals(switch (state) {
                    case "paid" -> PaymentService.Result.SUCCESS;
                    case "declined" -> PaymentService.Result.DECLINED;
                    default -> PaymentService.Result.REVIEW;
                }, result.get());
                verify(plugin.economy(), never()).transferChecked(player, 100L, false);
            }
        }
    }
}
