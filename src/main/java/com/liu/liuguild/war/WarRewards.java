package com.liu.liuguild.war;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.db.GuildRepository;
import com.liu.liuguild.model.Guild;
import com.liu.liuguild.model.GuildWar;
import com.liu.liuguild.config.WarMode;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 工会战奖励：outbox 行构建、玩家/工会发放、失败退回与补发。
 * <p>发放在主线程分帧执行（由 WarManager 的 settleQueue 驱动），outbox 状态写入走异步。</p>
 */
final class WarRewards {

    private final LiuGuild plugin;

    WarRewards(LiuGuild plugin) {
        this.plugin = plugin;
    }

    /** 结算前把玩家奖励整理成 outbox 行（纯内存，不写库）。 */
    List<GuildRepository.WarReward> buildRows(GuildWar war, String winnerId, WarMode mode) {
        if (mode == null) {
            return List.of();
        }
        double mult = mode.scheduled() ? Math.max(1.0, mode.seasonPointsMultiplier) : 1.0;
        List<GuildRepository.WarReward> rows = new ArrayList<>();
        for (GuildWar.Party party : war.parties()) {
            boolean won = winnerId != null && winnerId.equals(party.guildId());
            for (UUID u : new ArrayList<>(party.roster())) {
                rows.add(new GuildRepository.WarReward(war.id(), u, party.guildId(), won,
                        mode.key, (won ? mode.winPlayerMoney : mode.losePlayerMoney) * mult,
                        (int) Math.min(Integer.MAX_VALUE, Math.round((won ? mode.winPassXp : mode.losePassXp) * mult)),
                        won ? mode.winTitleId : 0));
            }
        }
        return rows;
    }

    /**
     * 发放工会资金奖励（受该模式每日上限约束）。
     *
     * @return 实际（预计）发放的点数，用于结算消息展示
     */
    long grantGuild(Guild guild, boolean won, boolean draw, WarMode mode, double multiplier) {
        if (guild == null) {
            return 0;
        }
        long nominal = wonGuildFunds(won, mode, multiplier);
        long granted = plugin.guilds().grantWarFunds(guild, nominal, mode.dailyGuildFundsCap);
        // 平局不计入胜/负，避免双方损失数被平局虚增；胜负记录只在有明确胜者时更新。
        if (!draw) {
            plugin.guilds().recordWarResult(guild, won);
        }
        return granted;
    }

    /**
     * 发放单个玩家的已领取奖励（结算与补发共用）。
     * <p>失败会把 outbox 行退回 PENDING 等下一轮重试；成功才标记 DONE。</p>
     */
    void grantPlayer(GuildWar war, GuildRepository.WarReward row, WarMode mode,
                     long guildFundsGranted, long guildFundsNominal) {
        pay(row, mode, success -> finishGrant(war, row, mode, guildFundsGranted, guildFundsNominal, success));
    }

    private void finishGrant(GuildWar war, GuildRepository.WarReward row, WarMode mode,
                             long guildFundsGranted, long guildFundsNominal, boolean success) {
        UUID uuid = row.player();
        boolean win = row.win();
        double money = row.money();
        int passXp = row.passXp();
        int titleId = row.titleId();
        boolean hasTitle = titleId > 0 && plugin.playerTitle() != null && plugin.playerTitle().available();

        if (!success) {
            // 指令只随现场结算执行，补发不重跑，避免因经济拒付漏掉独立的指令奖励。
            Player online = plugin.player(uuid);
            if (online != null) runCommands(online, win, mode, war);
            return;
        }
        markDone(row);

        Player player = plugin.player(uuid);
        if (player == null) {
            return;
        }
        // 分行展示：只列出「实际有值」的奖励，没有的项不占一行
        plugin.messages().sendRaw(player, win ? "war-reward-win-header" : "war-reward-lose-header");
        if (money > 0) {
            plugin.messages().sendRaw(player, "war-reward-line-money",
                    "money", plugin.economy().format(money));
        }
        if (guildFundsGranted > 0) {
            plugin.messages().sendRaw(player, "war-reward-line-funds", "funds", String.valueOf(guildFundsGranted));
        } else if (guildFundsNominal > 0) {
            plugin.messages().sendRaw(player, "war-reward-line-funds-capped",
                    "cap", String.valueOf(mode.dailyGuildFundsCap));
        }
        if (passXp > 0 && plugin.pass() != null && plugin.pass().available()) {
            plugin.messages().sendRaw(player, "war-reward-line-pass",
                    "pass_xp", String.valueOf(passXp),
                    "pass", mode.passId == null || mode.passId.isBlank() ? "通行证" : mode.passId);
        }
        if (hasTitle) {
            plugin.messages().sendRaw(player, "war-reward-line-title", "title", String.valueOf(titleId));
        }
        runCommands(player, win, mode, war);
        plugin.messages().sendRaw(player, "war-reward-footer");
    }

    /** 补发已领取的历史奖励（不发消息、不执行指令奖励）。 */
    void grantRecovered(GuildRepository.WarReward row, WarMode mode) {
        pay(row, mode, success -> {
            if (success) markDone(row);
        });
    }

    private void pay(GuildRepository.WarReward row, WarMode mode, java.util.function.Consumer<Boolean> done) {
        if (row.money() <= 0) {
            done.accept(finishPayment(row, mode, true, null));
            return;
        }
        var economy = plugin.economy();
        boolean paid = false;
        try {
            if (economy != null && economy.available()) {
                var player = plugin.offline(row.player());
                var stage = economy.confirmed(player, row.money(), true);
                if (stage != null) {
                    stage.whenComplete((credit, error) -> plugin.sync(() ->
                            done.accept(finishPayment(row, mode, credit, error))));
                    return;
                }
                paid = economy.transferChecked(player, row.money(), true);
            }
        } catch (Exception | LinkageError failure) {
            done.accept(finishPayment(row, mode, null, failure));
            return;
        }
        done.accept(finishPayment(row, mode, paid, null));
    }

    private boolean finishPayment(GuildRepository.WarReward row, WarMode mode, Boolean paid, Throwable creditError) {
        var pass = plugin.pass();
        var title = plugin.playerTitle();
        boolean hasPass = row.passXp() > 0 && pass != null && pass.available();
        boolean hasTitle = row.titleId() > 0 && title != null && title.available();
        String problem = null;
        if (creditError != null || paid == null) {
            problem = "金币结果不明 " + creditError;
        } else if (!paid) {
            if (!hasPass && !hasTitle) {
                release(row);
                return false;
            }
            problem = "金币未入账";
        }
        // 可选服务单独发放。混合奖励有任一结果不明时保留核对行，禁止连同已成功项重试。
        List<String> outcomes = new ArrayList<>();
        if (problem != null) outcomes.add(problem);
        if (hasPass) {
            try {
                pass.addXpChecked(row.player(), mode.passId, row.passXp());
            } catch (Exception | LinkageError failure) {
                outcomes.add("通行证经验未确认 " + failure);
            }
        }
        if (hasTitle) {
            try {
                title.grantChecked(row.player(), row.titleId());
            } catch (Exception | LinkageError failure) {
                outcomes.add("称号未确认 " + failure);
            }
        }
        if (outcomes.isEmpty()) return true;
        review(row, String.join("，", outcomes));
        return false;
    }

    void review(GuildRepository.WarReward row, String reason) {
        plugin.getLogger().severe("工会战奖励待核对，禁止整行重放 " + row + " " + reason);
        plugin.async(() -> {
            try {
                plugin.repo().reviewWarReward(row.warId(), row.player());
            } catch (Exception e) {
                plugin.getLogger().warning("登记工会战奖励核对失败 " + row + " " + e);
            }
        });
    }

    void markDone(GuildRepository.WarReward row) {
        plugin.async(() -> {
            try {
                plugin.repo().markWarRewardDone(row.warId(), row.player());
            } catch (Exception e) {
                plugin.getLogger().warning("标记工会战奖励完成失败: " + e.getMessage());
            }
        });
    }

    /** 发放失败时把行退回 PENDING（超过次数上限则 FAILED，等待人工）。 */
    private void release(GuildRepository.WarReward row) {
        plugin.async(() -> {
            try {
                plugin.repo().releaseWarReward(row.warId(), row.player());
            } catch (Exception e) {
                plugin.getLogger().warning("回退工会战奖励状态失败: " + e.getMessage());
            }
        });
    }

    /**
     * 执行自定义指令奖励，并把每条指令的「自定义名称」分行展示给玩家。
     * <p>{@code rewards.commands} 双方执行；{@code rewards.win-commands} 仅胜方；
     * {@code rewards.lose-commands} 仅负方（含平局）。</p>
     */
    private void runCommands(Player player, boolean win, WarMode mode, GuildWar war) {
        if (mode.extraRewards.isEmpty()) {
            return;
        }
        Guild guild = plugin.guilds().guildOf(player.getUniqueId());
        for (WarMode.CommandReward reward : mode.extraRewards) {
            if (!reward.appliesTo(win)) {
                continue;
            }
            boolean executed = false;
            for (String raw : reward.commands) {
                String cmd = applyPlaceholders(raw, player, guild, mode, war);
                if (cmd.isBlank()) {
                    continue;
                }
                try {
                    boolean accepted = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
                    if (!accepted) plugin.getLogger().warning("工会战指令奖励未被接受：" + cmd);
                    executed |= accepted;
                } catch (Throwable t) {
                    plugin.getLogger().warning("工会战指令奖励执行失败 [" + cmd + "]: " + t.getMessage());
                }
            }
            // 名称就是奖励展示文字；执行过的奖励才分行显示
            if (executed) {
                plugin.messages().sendRaw(player, "war-reward-line-command", "label", reward.name);
            }
        }
    }

    /** 替换指令奖励里的占位符。 */
    private String applyPlaceholders(String cmd, Player player, Guild guild, WarMode mode, GuildWar war) {
        String side = war == null || guild == null ? null : war.sideOfGuild(guild.id());
        int mine = war == null || side == null ? 0 : war.scoreOfSide(side);
        int theirs = war == null ? 0 : war.parties().stream()
                .filter(party -> guild == null || !party.guildId().equals(guild.id()))
                .mapToInt(GuildWar.Party::score).max().orElse(0);
        return cmd.replace("{player}", player.getName())
                .replace("{uuid}", player.getUniqueId().toString())
                .replace("{guild}", guild == null ? "" : com.liu.liuguild.util.Text.clean(guild.name()))
                .replace("{guild_id}", guild == null ? "" : guild.id())
                .replace("{mode}", mode.key)
                .replace("{score}", String.valueOf(mine))
                .replace("{enemy_score}", String.valueOf(theirs));
    }

    long wonGuildFunds(boolean win, WarMode mode, double multiplier) {
        return Math.round((win ? mode.winGuildFunds : mode.loseGuildFunds) * multiplier);
    }
}
