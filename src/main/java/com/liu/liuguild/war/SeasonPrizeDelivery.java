package com.liu.liuguild.war;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.war.SeasonRepository.Claim;
import com.liu.liuguild.war.SeasonRepository.Prize;
import org.bukkit.entity.Player;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.Executor;

/** 赛季个人奖励。数据库读写复用赛季串行队列，检查背包和执行控制台命令都在主线程。 */
final class SeasonPrizeDelivery {
    private final LiuGuild plugin;
    private final SeasonRepository repo;
    private final Executor io;
    private final WarRewardQueue<Claim> waiting = new WarRewardQueue<>();
    private final Set<UUID> warned = new HashSet<>();
    private volatile boolean closed;
    private volatile boolean polling;
    private long nextCheck;

    SeasonPrizeDelivery(LiuGuild plugin, SeasonRepository repo, Executor io) {
        this.plugin = plugin;
        this.repo = repo;
        this.io = io;
    }

    void tick(long now) {
        if (closed || polling || now < nextCheck) return;
        nextCheck = now + 5000L;
        var online = plugin.getServer().getOnlinePlayers().stream().map(Player::getUniqueId).toList();
        warned.retainAll(online);
        if (online.isEmpty()) return;
        polling = true;
        io.execute(() -> {
            try {
                List<Prize> ready = repo.readyPrizes(online);
                if (!ready.isEmpty()) plugin.sync(() -> prepare(ready));
            } catch (SQLException e) {
                plugin.getLogger().warning("查询赛季个人奖励失败：" + e.getMessage());
            } finally {
                polling = false;
            }
        });
    }

    private void prepare(List<Prize> ready) {
        if (closed) return;
        var eligible = ready.stream().filter(prize -> checkedReceiver(prize) != null).toList();
        if (eligible.isEmpty()) return;
        int batch = Math.max(1, plugin.settings().war.settleBatchPerTick);
        io.execute(() -> {
            int issued = 0;
            for (Prize prize : eligible) {
                if (closed) return;
                try {
                    Claim claim = repo.claim(prize);
                    if (claim == null) continue;
                    if (!waiting.track(List.of(claim))) {
                        repo.release(claim);
                        continue;
                    }
                    plugin.syncDelayed(() -> deliver(claim), issued++ / batch);
                } catch (SQLException e) {
                    plugin.getLogger().warning("认领赛季奖励失败：" + prize.event() + "/" + prize.player() + " " + e.getMessage());
                }
            }
        });
    }

    private Player checkedReceiver(Prize prize) {
        try {
            return receiver(prize);
        } catch (RuntimeException | LinkageError error) {
            if (warned.add(prize.player())) {
                plugin.getLogger().warning("检查赛季奖励领取条件失败，保留待发记录：" + prize.player()
                        + " " + error.getClass().getSimpleName());
            }
            return null;
        }
    }

    /** 只检查有待发记录的玩家。切服恢复、战纹混战、背包未就绪时保持待发。 */
    private Player receiver(Prize prize) {
        UUID id = prize.player();
        Player player = plugin.player(id);
        if (player == null || !player.isOnline() || player.isDead() || plugin.seasons().pendingTravel(id)
                || !plugin.war().readyForRally(id) || plugin.war().rallyGuard(id)) return null;
        int slots = 0;
        for (String line : prize.commands().split("\n")) {
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("ce item give ")) slots++;
            if (lower.startsWith("ce ") && !enabled(id, "CraftEngine")) return null;
            if (lower.startsWith("lp ") && !enabled(id, "LuckPerms")) return null;
        }
        if (slots > 0) {
            long free = Arrays.stream(player.getInventory().getStorageContents())
                    .filter(item -> item == null || item.getType().isAir()).count();
            if (free < slots) {
                if (warned.add(id)) player.sendMessage("§e[赛季工会战] 请在背包中留出 " + slots + " 个空格，系统将自动补发奖励。");
                return null;
            }
        }
        warned.remove(id);
        return player;
    }

    private boolean enabled(UUID player, String name) {
        if (plugin.getServer().getPluginManager().isPluginEnabled(name)) return true;
        if (warned.add(player)) plugin.getLogger().warning(name + " 未启用，暂缓发放赛季奖励：" + player);
        return false;
    }

    private void deliver(Claim claim) {
        if (!waiting.start(claim)) return;
        Prize prize = claim.prize();
        Player player = checkedReceiver(prize);
        if (player == null) {
            resolve(claim, null);
            return;
        }
        List<Integer> failed = new ArrayList<>();
        String[] commands = prize.commands().split("\n");
        var server = plugin.getServer();
        for (int i = 0; i < commands.length; i++) {
            String command = commands[i].replace("{player}", player.getName());
            try {
                if (server.dispatchCommand(server.getConsoleSender(), command)) continue;
            } catch (RuntimeException | LinkageError e) {
                plugin.getLogger().warning("赛季奖励命令异常：" + e.getClass().getSimpleName());
            }
            failed.add(i + 1);
        }
        resolve(claim, failed);
        if (failed.isEmpty()) {
            player.sendMessage("§6[赛季工会战] §a已执行你的排名奖励，请查收。");
        } else {
            plugin.getLogger().warning("赛季奖励需人工核查，赛事 " + prize.event() + " 玩家 " + prize.player() + " 失败行 " + failed);
            player.sendMessage("§e[赛季工会战] 部分奖励未确认，请联系管理员核查。");
        }
    }

    /** null 仅表示未开始执行。已执行过命令时绝不自动重放整批。 */
    private void resolve(Claim claim, List<Integer> failed) {
        io.execute(() -> {
            try {
                boolean updated = failed == null ? repo.release(claim) : repo.complete(claim, failed);
                if (updated) return;
            } catch (SQLException e) {
                plugin.getLogger().warning("写入赛季奖励状态失败：" + e.getMessage());
            }
            plugin.getLogger().warning("请核查赛季奖励记录：" + claim.prize().event() + "/" + claim.prize().player());
        });
    }

    void close() {
        closed = true;
        for (Claim claim : waiting.close()) resolve(claim, null);
    }
}
