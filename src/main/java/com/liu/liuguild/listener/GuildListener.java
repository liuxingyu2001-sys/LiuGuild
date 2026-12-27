package com.liu.liuguild.listener;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.model.Guild;
import com.liu.liuguild.model.GuildWar;
import com.liu.liuguild.model.WarState;
import com.liu.liuguild.module.GuildModule;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** 基础事件监听：在线状态、入服、友伤保护、工会战期间 PvP 限制。 */
public final class GuildListener implements GuildModule, Listener {

    private final LiuGuild plugin;

    public GuildListener(LiuGuild plugin) {
        this.plugin = plugin;
    }

    @Override
    public String id() {
        return "listener";
    }

    @Override
    public int order() {
        return 60;
    }

    @Override
    public void enable(LiuGuild plugin) {
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        plugin.war().beginLoginCheck(player);
        // 探测本服在代理里的登记名（用于工会战承办服判断与跨服传送）。
        plugin.bus().transfer().detect(player);
        plugin.bus().presence(player.getUniqueId(), player.getName());
        plugin.syncDelayed(() -> {
            if (!player.isOnline()) return;
            plugin.war().onPlayerJoinServer(player);
            plugin.war().notifyAcceptWindow(player);
            // 先给自动重连留出 Redis/传送时间，再处理托管恢复，避免把重连玩家送回出发地。
            // 10 tick 先试本地重连；30 tick 再补一次，覆盖跨服镜像/Redis 标记稍晚到达。
            plugin.syncDelayed(() -> plugin.war().autoRejoin(player), 10L);
            plugin.syncDelayed(() -> plugin.war().autoRejoin(player), 30L);
            plugin.syncDelayed(() -> plugin.war().recoverPendingEscrow(player), 50L);
            plugin.mail().notifyOnJoin(player);
            plugin.guildChat().refresh();
            // 记录工会活跃时间（节流：距上次活跃超过 1 小时才写库）
            Guild guild = plugin.guilds().guildOf(player.getUniqueId());
            if (guild != null && System.currentTimeMillis() - guild.lastActiveAt() > 3_600_000L) {
                guild.touchActive();
                plugin.guilds().saveGuild(guild);
            }
        }, 2L); // 只等客户端 join 收尾；入场标记在传送前已写好，不必固定等 1 秒
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onQuit(PlayerQuitEvent event) {
        plugin.bus().markRecentLeave(event.getPlayer().getUniqueId());
        plugin.bus().clearPresence(event.getPlayer().getUniqueId(), event.getPlayer().getName());
        plugin.guildChat().forget(event.getPlayer());
        plugin.war().onPlayerQuit(event.getPlayer());
        // Sparrow 会话窗口持有 Player/Inventory，退出时必须清掉。
        if (plugin.sparrowUi() != null) plugin.sparrowUi().closeWindow(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        Player attacker = resolveAttacker(event);
        if (attacker == null || attacker.getUniqueId().equals(victim.getUniqueId())) {
            return;
        }
        Guild ga = plugin.guilds().guildOf(attacker.getUniqueId());
        Guild gb = plugin.guilds().guildOf(victim.getUniqueId());

        // 同工会友伤保护
        if (ga != null && gb != null && ga.id().equals(gb.id()) && !plugin.guilds().allowsMemberPvp(ga)) {
            event.setCancelled(true);
            return;
        }

        // 工会战期间：仅允许交战双方在 ACTIVE 阶段互相伤害
        if (plugin.war() != null) {
            boolean attackerInWar = plugin.war().isInWar(attacker.getUniqueId());
            boolean victimInWar = plugin.war().isInWar(victim.getUniqueId());
            if (attackerInWar || victimInWar) {
                if (!isValidWarPvp(attacker, victim, ga, gb)) {
                    event.setCancelled(true);
                }
            }
        }
    }

    private boolean isValidWarPvp(Player attacker, Player victim, Guild ga, Guild gb) {
        if (ga == null || gb == null || ga.id().equals(gb.id())) {
            return false;
        }
        GuildWar war = plugin.war().warOf(ga.id());
        if (war == null || war.state() != WarState.ACTIVE || !war.hostile(ga.id(), gb.id())) {
            return false;
        }
        String world = war.arenaWorld();
        if (world != null && !world.isBlank()) {
            return attacker.getWorld().getName().equals(world) && victim.getWorld().getName().equals(world);
        }
        return true;
    }

    private Player resolveAttacker(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player p) {
            return p;
        }
        if (event.getDamager() instanceof Projectile projectile && projectile.getShooter() instanceof Player p) {
            return p;
        }
        return null;
    }
}
