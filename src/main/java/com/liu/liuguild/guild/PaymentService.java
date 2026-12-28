package com.liu.liuguild.guild;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.db.PaymentLedger;
import com.liu.liuguild.db.PaymentLedger.Order;
import com.liu.liuguild.hook.PlayerPointsHook;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.sql.SQLException;
import java.util.UUID;
import java.util.function.Consumer;

/** JDBC 在异步线程，Vault/PlayerPoints 只在主线程。外部调用结果不明时禁止重放。 */
public final class PaymentService {
    public enum Result { SUCCESS, DECLINED, REVERSED, REVIEW }
    private final LiuGuild plugin;
    private final PaymentLedger ledger;

    public PaymentService(LiuGuild plugin) {
        this.plugin = plugin;
        ledger = new PaymentLedger(plugin.db());
    }

    public void submit(Player player, String guild, String action, String currency, long amount,
                       long bankDelta, PaymentLedger.Mutation mutation, Consumer<Result> callback) {
        Order o = new Order(UUID.randomUUID().toString(), plugin.serverId(), player.getUniqueId(),
                guild, action, currency, amount, bankDelta);
        run(o, callback, () -> {
            if (!ledger.begin(o)) {
                finish(callback, Result.DECLINED);
            } else if (bankDelta < 0) {
                if (ledger.move(o, "PAYOUT_DUE", "PAYING")) external(o, player, "PAYING", null, callback);
                else finish(callback, Result.REVIEW);
            } else {
                external(o, player, "CHARGING", mutation, callback);
            }
        });
    }

    private void external(Order o, OfflinePlayer player, String phase, PaymentLedger.Mutation mutation,
                          Consumer<Result> callback) {
        plugin.sync(() -> {
            boolean credit = !"CHARGING".equals(phase);
            boolean success;
            try {
                var guild = plugin.guilds().guildOf(o.player());
                boolean allowed = guild != null && o.guild().equals(guild.id());
                if (o.bankDelta() == 0 && player instanceof Player buyer)
                    allowed |= buyer.hasPermission("liuguild.admin");
                if ("MONEY".equals(o.currency()) && (credit || (player.isOnline() && allowed))) {
                    var stage = plugin.economy().confirmed(player, o.amount(), credit);
                    if (stage != null) {
                        stage.whenComplete((paid, error) -> plugin.sync(() -> {
                            if (error != null || paid == null) review(o, phase, callback, error);
                            else settle(o, phase, mutation, callback, paid);
                        }));
                        return;
                    }
                }
                success = (credit || (player.isOnline() && allowed)) && switch (o.currency()) {
                    case "PLAYER_POINTS" -> new PlayerPointsHook().changeChecked(o.player(), o.amount(), credit);
                    case "MONEY" -> plugin.economy().transferChecked(player, o.amount(), credit);
                    default -> throw new IllegalArgumentException(o.currency());
                };
            } catch (Exception | LinkageError e) {
                review(o, phase, callback, e);
                return;
            }
            settle(o, phase, mutation, callback, success);
        });
    }

    private void review(Order o, String phase, Consumer<Result> callback, Throwable failure) {
        plugin.getLogger().severe("外部交易结果未知，请核账 " + o.id() + ": " + failure);
        run(o, callback, () -> {
            ledger.move(o, phase, "REVIEW");
            finish(callback, Result.REVIEW);
        });
    }

    private void settle(Order o, String phase, PaymentLedger.Mutation mutation,
                        Consumer<Result> callback, boolean success) {
        run(o, callback, () -> {
            switch (phase) {
                case "CHARGING" -> {
                    if (!success) {
                        ledger.move(o, phase, "DECLINED");
                        finish(callback, Result.DECLINED);
                    } else if (ledger.move(o, phase, "CHARGED")) {
                        // 落库异常保留 CHARGED，恢复线程只会领取尚未完成的扣款。
                        if (ledger.move(o, "CHARGED", "DONE", mutation)) finish(callback, Result.SUCCESS);
                        else refund(o, "CHARGED", callback);
                    } else finish(callback, Result.REVIEW);
                }
                case "PAYING" -> {
                    if (success && ledger.move(o, phase, "DONE")) finish(callback, Result.SUCCESS);
                    else if (!success && ledger.move(o, phase, "REVERSE_DUE"))
                        reverseBank(o, "REVERSE_DUE", callback);
                    else finish(callback, Result.REVIEW);
                }
                case "REFUNDING" -> {
                    boolean recorded = ledger.move(o, phase, success ? "REVERSED" : "REFUND_DUE");
                    if (!success) plugin.getLogger().severe("退款未成功，等待重试 " + o.id());
                    finish(callback, success && recorded ? Result.REVERSED : Result.REVIEW);
                }
                default -> throw new IllegalStateException(phase);
            }
        });
    }

    private void reverseBank(Order o, String phase, Consumer<Result> callback) throws SQLException {
        boolean ok = ledger.move(o, phase, "REVERSED",
                c -> plugin.repo().addBank(c, o.guild(), -o.bankDelta()));
        if (!ok) plugin.getLogger().warning("取款回滚未完成，请核对 " + o.id());
        finish(callback, ok ? Result.REVERSED : Result.REVIEW);
    }

    private void refund(Order o, String phase, Consumer<Result> callback) throws SQLException {
        if (ledger.move(o, phase, "REFUNDING")) {
            plugin.sync(() -> external(o, Bukkit.getOfflinePlayer(o.player()), "REFUNDING", null, callback));
        } else finish(callback, Result.REVIEW);
    }

    /** 仅接管本服流水。外部调用中断时无从确认服务商是否已执行，只报警。 */
    public void recover(boolean startup) {
        String server = plugin.serverId();
        plugin.async(() -> {
            try {
                for (var pending : ledger.pending(server, startup ? Long.MAX_VALUE
                        : System.currentTimeMillis() - 120_000, startup)) {
                    Order o = pending.order();
                    Consumer<Result> refresh = result -> {
                        if (result == Result.REVERSED) {
                            plugin.guilds().reloadGuild(o.guild());
                            plugin.broadcastGuildChange(o.guild());
                        }
                    };
                    try {
                        switch (pending.phase()) {
                            case "CHARGED", "REFUND_DUE" -> refund(o, pending.phase(), refresh);
                            case "PAYOUT_DUE", "REVERSE_DUE" -> reverseBank(o, pending.phase(), refresh);
                            default -> plugin.getLogger().severe("外部交易需人工核账 " + o.id() + " " + pending.phase());
                        }
                    } catch (Exception e) { plugin.getLogger().severe("补偿失败 " + o.id() + ": " + e); }
                }
            } catch (Exception e) { plugin.getLogger().severe("读取交易流水失败: " + e); }
        });
    }

    private void finish(Consumer<Result> callback, Result result) {
        plugin.sync(() -> callback.accept(result));
    }

    @FunctionalInterface
    private interface Work { void execute() throws SQLException; }

    private void run(Order o, Consumer<Result> callback, Work work) {
        plugin.async(() -> {
            try { work.execute(); }
            catch (Exception e) {
                plugin.getLogger().severe("交易待核对 " + o.id() + ": " + e);
                finish(callback, Result.REVIEW);
            }
        });
    }
}
