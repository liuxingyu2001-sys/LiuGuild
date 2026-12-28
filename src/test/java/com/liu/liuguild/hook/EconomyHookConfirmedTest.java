package com.liu.liuguild.hook;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EconomyHookConfirmedTest {
    public static class Provider {
        int count;

        public EconomyResponse withdraw(OfflinePlayer player, double requested) {
            return new EconomyResponse(1, 0, EconomyResponse.ResponseType.SUCCESS, "");
        }
        final CompletableFuture<EconomyResponse> reply = new CompletableFuture<>();
        public boolean supportsConfirmedTransfers() { return true; }
        public CompletionStage<EconomyResponse> transferConfirmedAsync(UUID player, double amount, boolean credit) {
            count++;
            return reply;
        }
    }

    @Test void reflectionChecksTheActualAmountAndNeverTreatsNullAsDecline() throws Exception {
        var player = mock(OfflinePlayer.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        for (String state : java.util.List.of("accepted", "declined", "wrong", "unknown")) {
            var plugin = mock(org.bukkit.plugin.Plugin.class, RETURNS_DEEP_STUBS);
            when(plugin.isEnabled()).thenReturn(true);
            var hook = new EconomyHook(plugin);
            var provider = new Provider();
            var econ = EconomyHook.class.getDeclaredField("economy");
            econ.setAccessible(true);
            econ.set(hook, provider);
            var success = EconomyHook.class.getDeclaredField("transactionSuccessMethod");
            success.setAccessible(true);
            success.set(hook, EconomyResponse.class.getMethod("transactionSuccess"));
            var serviceType = EconomyHook.class.getDeclaredField("serviceType");
            serviceType.setAccessible(true);
            serviceType.set(hook, Provider.class);
            try (var bukkit = mockStatic(org.bukkit.Bukkit.class)) {
                var owner = mock(org.bukkit.plugin.Plugin.class);
                when(owner.isEnabled()).thenReturn(true);
                var services = mock(org.bukkit.plugin.ServicesManager.class);
                bukkit.when(org.bukkit.Bukkit::getServicesManager).thenReturn(services);
                assertFalse(hook.confirmed(player, 42, false).toCompletableFuture().getNow(null));
                assertEquals(0, provider.count);
                when(services.getRegistration(Provider.class)).thenReturn(new org.bukkit.plugin.RegisteredServiceProvider<>(
                        Provider.class, provider, org.bukkit.plugin.ServicePriority.Normal, owner));
                var debit = EconomyHook.class.getDeclaredField("withdrawMethod");
                debit.setAccessible(true);
                debit.set(hook, Provider.class.getMethod("withdraw", OfflinePlayer.class, double.class));
                assertThrows(IllegalStateException.class, () -> hook.transferChecked(player, 100, false));
                assertFalse(hook.withdraw(player, 100));
                assertTrue(hook.withdraw(player, 1));
                var result = hook.confirmed(player, 42, false).toCompletableFuture();
                assertFalse(result.isDone());
                if (state.equals("accepted")) when(plugin.isEnabled()).thenReturn(false);
                provider.reply.complete(state.equals("unknown") ? null : new EconomyResponse(state.equals("wrong") ? 1 : 42,
                        0, state.equals("declined") ? EconomyResponse.ResponseType.FAILURE : EconomyResponse.ResponseType.SUCCESS, ""));
                if (state.equals("accepted")) verify(plugin.getLogger()).severe(contains("成功=true"));
                assertEquals(1, provider.count);
                if (state.equals("wrong") || state.equals("unknown")) assertTrue(result.isCompletedExceptionally());
                else assertEquals(state.equals("accepted"), result.getNow(null));
            }
        }
    }
}
