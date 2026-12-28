package com.liu.liuguild.guild;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.api.event.GuildBankEvent;
import com.liu.liuguild.api.event.GuildCheckinEvent;
import com.liu.liuguild.api.event.GuildCreateEvent;
import com.liu.liuguild.api.event.GuildDisbandEvent;
import com.liu.liuguild.api.event.GuildJoinEvent;
import com.liu.liuguild.api.event.GuildLeaveEvent;
import com.liu.liuguild.api.event.GuildLevelUpEvent;
import com.liu.liuguild.config.GuildSettings;
import com.liu.liuguild.config.IconDef;
import com.liu.liuguild.crossserver.CrossServerBus;
import com.liu.liuguild.db.CheckinLedger;
import com.liu.liuguild.model.Guild;
import com.liu.liuguild.model.GuildMember;
import com.liu.liuguild.model.GuildRank;
import com.liu.liuguild.util.Text;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工会核心管理器：内存缓存 + 异步持久化 + 跨服失效广播。
 * <p>缓存是「全量」的：启动时载入全部工会与成员，成员关系查询零 IO，
 * 可在主线程安全调用；写操作立即改内存、异步落库，并通过 Redis 通知其它子服刷新。</p>
 */
public final class GuildManager {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private final LiuGuild plugin;
    // 缓存引用可整体原子替换，避免重载期间出现短暂的“无工会”状态。
    private volatile Map<String, Guild> guilds = new ConcurrentHashMap<>();
    private volatile Map<UUID, String> memberIndex = new ConcurrentHashMap<>();
    // 名称/标签索引同样整体替换：clear()+重填会让主线程查询出现“工会不存在”的空档。
    private volatile Map<String, String> nameIndex = new ConcurrentHashMap<>();
    private volatile Map<String, String> tagIndex = new ConcurrentHashMap<>();
    /** 正在创建中的名称/标签预留（归一化），避免并发创建同名。 */
    private final Set<String> pendingNames = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingTags = ConcurrentHashMap.newKeySet();
    /** 入会邀请子系统（本地登记 + 跨服投递）。 */
    private final GuildInvites inviteService;
    /** 僵尸工会清理与跨服在线统计。 */
    private final GuildCleanup cleanupService;
    /** 排行榜排序缓存。 */
    private final GuildRanking ranking;
    /** 本地写版本；异步全量重载发现版本变化时丢弃旧快照重试，避免覆盖刚发生的变更。 */
    private final java.util.concurrent.atomic.AtomicLong mutationVersion = new java.util.concurrent.atomic.AtomicLong();
    private final Set<UUID> awaitingChanges = ConcurrentHashMap.newKeySet();
    private final Set<UUID> checkingIn = ConcurrentHashMap.newKeySet();
    /** 正在写库的会长转让；防止并发双击把旧会长降级两次/覆盖新转让。 */
    private final Set<String> transfers = ConcurrentHashMap.newKeySet();
    /**
     * 是否已完成过一次全量载入。启动时 {@code guilds} 先是空表，此时
     * {@link #guildOf(UUID)} 返回 null 并不代表玩家真的没有工会；依赖“是否在会”
     * 做清理的模块（如 PlayerTitle 公会名称号）必须等这个标记为 true 才能判定无会。
     */
    private volatile boolean loadedOnce;

    public GuildManager(LiuGuild plugin) {
        this.plugin = plugin;
        this.inviteService = new GuildInvites(plugin, this);
        this.cleanupService = new GuildCleanup(plugin, this);
        this.ranking = new GuildRanking(this);
    }

    private GuildSettings conf() {
        return plugin.settings().guild;
    }

    // =====================================================================
    // 载入 / 查询
    // =====================================================================

    /** 异步全量重载（启动与周期刷新）。 */
    public void reloadAll() {
        reloadAll(0);
    }

    private void reloadAll(int attempt) {
        long startVersion = mutationVersion.get();
        plugin.async(() -> {
            try {
                List<Guild> loaded = plugin.repo().loadGuilds();
                List<GuildMember> members = plugin.repo().loadMembers();
                Map<String, Guild> fresh = new ConcurrentHashMap<>();
                Map<UUID, String> idx = new ConcurrentHashMap<>();
                for (Guild g : loaded) {
                    fresh.put(g.id(), g);
                }
                for (GuildMember m : members) {
                    Guild g = fresh.get(m.guildId());
                    if (g == null) {
                        continue;
                    }
                    g.putMember(m);
                    idx.put(m.uuid(), m.guildId());
                }
                if (mutationVersion.get() != startVersion && attempt < 3) {
                    plugin.sync(() -> reloadAll(attempt + 1));
                    return;
                }
                guilds = fresh;
                memberIndex = idx;
                rebuildIndexes();
                loadedOnce = true;
                plugin.sync(() -> { if (plugin.guildChat() != null) plugin.guildChat().refresh(); });
            } catch (Exception e) {
                plugin.getLogger().warning("载入工会数据失败: " + e.getMessage());
            }
        });
    }

    private void rebuildIndexes() {
        Map<String, String> names = new ConcurrentHashMap<>();
        Map<String, String> tags = new ConcurrentHashMap<>();
        for (Guild g : guilds.values()) {
            // 名称可能带颜色代码：索引/重名统一按去色文本，避免同一显示名用不同颜色绕过占用。
            names.put(Text.clean(g.name()).toLowerCase(Locale.ROOT), g.id());
            tags.put(g.tag().toLowerCase(Locale.ROOT), g.id());
        }
        nameIndex = names;
        tagIndex = tags;
    }

    public Guild guild(String id) {
        return id == null ? null : guilds.get(id);
    }

    /** 是否已完成过一次全量载入（启动初期为空表，不能据此判定玩家无工会）。 */
    public boolean loaded() {
        return loadedOnce;
    }

    public Guild guildByName(String name) {
        if (name == null) {
            return null;
        }
        // 玩家输入的名称可能带颜色代码，也可能是纯文本；统一按去色文本匹配。
        String id = nameIndex.get(Text.clean(name).toLowerCase(Locale.ROOT));
        if (id != null) {
            return guilds.get(id);
        }
        // 兜底：允许用 id 直接查
        return guilds.get(name);
    }

    /**
     * 玩家可见的工会标签文本。{@code guild.tag.show=false}（默认）时返回空串：
     * 标签仍然自动生成并用于内部唯一性/旧数据兼容，但不再出现在列表、GUI、PAPI 等对外展示中。
     */
    public String tagDisplay(Guild g) {
        if (g == null) {
            return "";
        }
        return conf().showTag ? g.tag() : "";
    }

    public Guild guildOf(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        String id = memberIndex.get(uuid);
        return id == null ? null : guilds.get(id);
    }

    public boolean isInGuild(UUID uuid) {
        return memberIndex.containsKey(uuid);
    }

    public Collection<Guild> all() {
        return guilds.values();
    }

    public int guildCount() {
        return guilds.size();
    }

    public List<Guild> top(String column, int limit) {
        return ranking.top(column, limit);
    }

        /** 只刷新某成员关联的工会，避免 MEMBER_CHANGED 空 guild 时全量 reloadAll。 */
    public void reloadMember(UUID uuid) {
        if (uuid == null) return;
        plugin.async(() -> {
            try {
                String guildId = plugin.repo().guildIdOf(uuid);
                if (guildId == null) {
                    Guild old = guildOf(uuid);
                    if (old != null) guildId = old.id();
                }
                if (guildId != null) reloadGuild(guildId);
            } catch (Exception e) {
                plugin.getLogger().warning("刷新成员所属工会失败(" + uuid + "): " + e.getMessage());
            }
        });
    }

    public void reloadGuild(String guildId) {
        if (guildId == null) {
            return;
        }
        plugin.async(() -> {
            try {
                Guild g = plugin.repo().loadGuild(guildId);
                if (g == null) {
                    Guild old = guilds.remove(guildId);
                    if (old != null) {
                        for (UUID uuid : old.memberMap().keySet()) {
                            memberIndex.remove(uuid, guildId);
                        }
                    }
                    rebuildIndexes();
                    return;
                }
                for (GuildMember m : plugin.repo().loadMembers(guildId)) {
                    g.putMember(m);
                }
                // 先构建完整的新对象，再原子替换，过程中不会出现“查不到工会”。
                Guild old = guilds.put(guildId, g);
                if (old != null) {
                    for (UUID uuid : old.memberMap().keySet()) {
                        if (!g.hasMember(uuid)) {
                            memberIndex.remove(uuid, guildId);
                        }
                    }
                }
                for (GuildMember m : g.members()) {
                    memberIndex.put(m.uuid(), guildId);
                }
                rebuildIndexes();
                plugin.sync(() -> { if (plugin.guildChat() != null) plugin.guildChat().refresh(); });
            } catch (Exception e) {
                plugin.getLogger().warning("刷新工会 " + guildId + " 失败: " + e.getMessage());
            }
        });
    }

    // =====================================================================
    // 创建 / 解散
    // =====================================================================

    /** {@code guilds.name} 列长度（VARCHAR(64)）：带颜色代码的原始名称不能超过该上限。 */
    private static final int NAME_RAW_MAX = 64;

    /** 允许在工会名（创建 / 改名）中使用颜色代码的权限。 */
    public static final String PERMISSION_NAME_COLORS = "liuguild.name.color";

    /** 进程启动时间：关服 upsert 只补插“本进程内新建”的行，避免把别服已删除的工会/成员复活。 */
    private final long startedAt = System.currentTimeMillis();

    /**
     * 创建工会。
     * <p>名称允许旧版颜色代码（见 {@code guild.name.allow-colors}），长度/重名按去色文本判断；
     * 标签不再由玩家填写，按名称自动生成（{@code tag} 参数保留只为兼容旧调用方，始终忽略）。</p>
     */
    public boolean create(Player player, String name, String tag) {
        if (!player.hasPermission("liuguild.create")) {
            plugin.messages().send(player, "no-permission");
            return false;
        }
        GuildSettings c = conf();
        String rawName = name == null ? "" : name.strip();
        String cleanName = Text.clean(rawName);
        // 标签不再由玩家/管理员填写：始终按名称自动生成；tag 参数保留只为兼容旧调用方。
        boolean colorsAllowed = c.nameAllowColors && player.hasPermission(PERMISSION_NAME_COLORS);
        if (!colorsAllowed && Text.hasLegacyCode(rawName)) {
            plugin.messages().send(player, c.nameAllowColors ? "name-color-no-permission" : "create-name-invalid",
                    "min", c.nameMin, "max", c.nameMax);
            return false;
        }
        if (!validGuildName(rawName, cleanName, c, colorsAllowed)) {
            plugin.messages().send(player, "create-name-invalid", "min", c.nameMin, "max", c.nameMax);
            return false;
        }
        String tagValue = autoTag(cleanName, c, null);
        if (isInGuild(player.getUniqueId())) {
            Guild cur = guildOf(player.getUniqueId());
            plugin.messages().send(player, "already-in-guild", "guild", cur == null ? "" : cur.name());
            return false;
        }
        String normName = cleanName.toLowerCase(Locale.ROOT);
        String normTag = tagValue.toLowerCase(Locale.ROOT);
        if (nameIndex.containsKey(normName) || !pendingNames.add(normName)) {
            plugin.messages().send(player, "create-name-taken", "name", rawName);
            return false;
        }
        pendingTags.add(normTag);
        // 退款只认本次实际扣费。写库期间玩家可能离线、权限变化或切换经济后端。
        double chargedAmount = c.createCost > 0 && plugin.economy().available()
                && !player.hasPermission("liuguild.create.free") ? c.createCost : 0;
        if (chargedAmount > 0 && !plugin.economy().has(player, chargedAmount)) {
            pendingNames.remove(normName);
            pendingTags.remove(normTag);
            plugin.messages().send(player, "create-cost-missing", "cost", plugin.economy().format(c.createCost));
            return false;
        }

        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        Guild g = new Guild(id, rawName, tagValue, player.getUniqueId(), player.getName(),
                "", "", false, now, now, 0, 1, 0, 0, 0, plugin.serverId(), 1,
                conf().defaultIcon);
        g.memberPvp(c.friendlyFire);
        GuildMember leader = new GuildMember(player.getUniqueId(), player.getName(), id,
                GuildRank.LEADER, now, 0, 0, 0);
        g.putMember(leader);
        return payForChange(player, chargedAmount, "create/" + id,
                () -> !isInGuild(player.getUniqueId()), () -> {
                    pendingNames.remove(normName);
                    pendingTags.remove(normTag);
                }, "create-cost-missing", () -> {
            mutationVersion.incrementAndGet();
            guilds.put(id, g);
            memberIndex.put(player.getUniqueId(), id);
            rebuildIndexes();
            plugin.async(() -> {
                try {
                    if (plugin.repo().nameOrTagTaken(cleanName, tagValue, id)) {
                        rollbackCreate(player, g, id, chargedAmount, "create-name-taken");
                        return;
                    }
                    plugin.repo().insertGuildWithLeader(g, leader);
                } catch (Exception e) {
                    if (com.liu.liuguild.db.GuildRepository.isDuplicateKey(e)) {
                        plugin.getLogger().info("创建工会名称/标签冲突（并发）: " + cleanName);
                        rollbackCreate(player, g, id, chargedAmount, "create-name-taken");
                    } else {
                        plugin.getLogger().warning("创建工会写库失败: " + e.getMessage());
                        rollbackCreate(player, g, id, chargedAmount, "create-failed");
                    }
                    return;
                }
                // 创建已提交，通知失败不应撤销本地工会或退还创建费。
                try {
                    plugin.broadcastGuildChange(id);
                } catch (RuntimeException e) {
                    plugin.getLogger().warning("工会已创建但广播失败 guild=" + id + " " + e);
                }
                plugin.sync(() -> {
                    pendingNames.remove(normName);
                    pendingTags.remove(normTag);
                    plugin.messages().send(player, "create-success", "guild", rawName);
                    Bukkit.getPluginManager().callEvent(new GuildCreateEvent(g, player));
                    if (plugin.webhook() != null) {
                        plugin.webhook().guildCreate(g, player.getName());
                    }
                });
            });
        });
    }

    private boolean payForChange(Player payer, double amount, String action,
                                 java.util.function.BooleanSupplier current, Runnable release,
                                 String declined, Runnable apply) {
        if (amount <= 0) {
            apply.run();
            return true;
        }
        UUID id = payer.getUniqueId();
        if (!awaitingChanges.add(id)) {
            release.run();
            plugin.messages().send(payer, "guild-payment-wait");
            return false;
        }
        var stage = plugin.economy().confirmed(payer, amount, false);
        if (stage == null) {
            try {
                boolean paid;
                try {
                    paid = plugin.economy().transferChecked(payer, amount, false);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                    release.run();
                    plugin.getLogger().severe("工会扣款结果不明，请核账 player=" + id + " action=" + action
                            + " amount=" + amount + " " + error);
                    plugin.messages().send(payer, "guild-payment-review");
                    return false;
                }
                if (!paid) {
                    release.run();
                    plugin.messages().send(payer, declined, "cost", plugin.economy().format(amount));
                    return false;
                }
                apply.run();
                return true;
            } finally {
                awaitingChanges.remove(id);
            }
        }
        String detail = " player=" + id + " action=" + action + " amount=" + amount;
        plugin.getLogger().info("工会变更等待扣款确认" + detail);
        stage.whenComplete((paid, error) -> plugin.sync(() -> {
            try {
                if (error != null || paid == null) {
                    release.run();
                    plugin.getLogger().severe("工会扣款结果不明，请核账" + detail + " " + error);
                    plugin.messages().send(payer, "guild-payment-review");
                } else if (!paid) {
                    release.run();
                    plugin.messages().send(payer, declined, "cost", plugin.economy().format(amount));
                } else if (!payer.isOnline() || !current.getAsBoolean()) {
                    release.run();
                    refundChange(payer, amount, action);
                } else {
                    apply.run();
                }
            } catch (RuntimeException | LinkageError failure) {
                plugin.getLogger().severe("工会变更执行异常，请核账" + detail + " " + failure);
            } finally {
                awaitingChanges.remove(id);
            }
        }));
        return true;
    }

    private void refundChange(Player player, double amount, String action) {
        String detail = " player=" + player.getUniqueId() + " action=" + action + " amount=" + amount;
        var stage = plugin.economy().confirmed(player, amount, true);
        if (stage == null) {
            if (!plugin.economy().deposit(player, amount)) plugin.getLogger().severe("工会退款失败，请核账" + detail);
            return;
        }
        var log = plugin.getLogger();
        stage.whenComplete((paid, error) -> {
            if (error != null || !Boolean.TRUE.equals(paid)) log.severe("工会退款未确认，请核账" + detail);
        });
    }

    private void rollbackCreate(Player player, Guild guild, String id, double chargedAmount, String message) {
        plugin.sync(() -> {
            pendingNames.remove(Text.clean(guild.name()).toLowerCase(Locale.ROOT));
            pendingTags.remove(guild.tag().toLowerCase(Locale.ROOT));
            guilds.remove(id, guild);
            memberIndex.remove(player.getUniqueId(), id);
            rebuildIndexes();
            if (chargedAmount > 0) refundChange(player, chargedAmount, "create/" + id);
            plugin.messages().send(player, message, "name", guild.name());
        });
    }

    /** 关服前同步刷写全部内存数据（主线程调用，尽力而为）。 */
    public void saveAllSync() {
        // 先补做关服窗口内没跑完的解散删除，否则重启后这些工会会“复活”。
        flushPendingDisbands();
        List<Guild> gs = new ArrayList<>(guilds.values());
        List<GuildMember> ms = new ArrayList<>();
        for (Guild g : gs) {
            ms.addAll(g.memberMap().values());
        }
        try {
            plugin.repo().flushAll(gs, ms, startedAt);
            plugin.getLogger().info("关服前已刷写 " + gs.size() + " 个工会 / " + ms.size() + " 名成员。");
        } catch (Exception e) {
            plugin.getLogger().warning("关服前刷写工会数据失败: " + e.getMessage());
        }
        // 刷写之后再补删除：顺序反过来会被 flushAll 的成员 upsert 重新写回。
        flushPendingMemberRemovals();
    }

    /** 待执行的成员删除；异步失败后自动重试，关服窗口内未完成时也由 saveAllSync 补跑。 */
    private final Map<UUID, MemberRemoval> pendingMemberRemovals = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean memberRemovalRetryScheduled =
            new java.util.concurrent.atomic.AtomicBoolean();

    private record MemberRemoval(String guildId, long joinedAt) {
    }

    private void flushPendingMemberRemovals() {
        for (Map.Entry<UUID, MemberRemoval> e : new ArrayList<>(pendingMemberRemovals.entrySet())) {
            MemberRemoval pending = e.getValue();
            try {
                plugin.repo().removeMember(e.getKey(), pending.guildId(), pending.joinedAt());
                pendingMemberRemovals.remove(e.getKey(), pending);
                plugin.broadcastMemberChange(e.getKey(), pending.guildId());
                plugin.broadcastGuildChange(pending.guildId());
            } catch (Exception ex) {
                plugin.getLogger().warning("补删成员关系失败（稍后重试） " + e.getKey() + ": " + ex.getMessage());
            }
        }
    }

    /** 退会/踢人写库失败后每 30 秒补删一次；重入会由 joined_at 守卫保护。 */
    private void scheduleMemberRemovalRetry() {
        if (!memberRemovalRetryScheduled.compareAndSet(false, true)) {
            return;
        }
        plugin.syncDelayed(() -> plugin.async(() -> {
            try {
                flushPendingMemberRemovals();
            } finally {
                memberRemovalRetryScheduled.set(false);
                if (!pendingMemberRemovals.isEmpty()) {
                    scheduleMemberRemovalRetry();
                }
            }
        }), 20L * 30L);
    }

    /** 待执行的解散删除（解散先删内存、异步删库；失败后自动重试，关服时也必须补跑）。 */
    private final Set<String> pendingDisbands = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean disbandRetryScheduled =
            new java.util.concurrent.atomic.AtomicBoolean();

    private void flushPendingDisbands() {
        for (String id : new ArrayList<>(pendingDisbands)) {
            try {
                plugin.repo().deleteGuild(id, plugin.settings().warehouse.disbandRetentionDays);
                pendingDisbands.remove(id);
            } catch (Exception e) {
                plugin.getLogger().warning("删除已解散工会失败（稍后重试） " + id + ": " + e.getMessage());
            }
        }
    }

    /** 解散写库失败不能只等关服：每 30 秒重试一次，避免数据库恢复前工会“复活”。 */
    private void scheduleDisbandRetry() {
        if (!disbandRetryScheduled.compareAndSet(false, true)) {
            return;
        }
        plugin.syncDelayed(() -> plugin.async(() -> {
            try {
                flushPendingDisbands();
            } finally {
                disbandRetryScheduled.set(false);
                if (!pendingDisbands.isEmpty()) {
                    scheduleDisbandRetry();
                }
            }
        }), 20L * 30L);
    }

    /**
     * 校验内存数据一致性：member_count、会长成员关系、双向成员索引。
     *
     * @param fix true = 修正发现的问题
     * @return 问题描述列表（空 = 一致）
     */
    public List<String> verifyData(boolean fix) {
        List<String> issues = new ArrayList<>();
        for (Guild g : guilds.values()) {
            int actual = g.memberMap().size();
            if (g.memberCount() != actual) {
                issues.add("工会 " + g.name() + " member_count=" + g.memberCount() + " 实际=" + actual);
                if (fix) {
                    g.memberCount(actual);
                    // member_count 只走原子路径：整行保存不再写这一列。
                    String gid = g.id();
                    plugin.async(() -> {
                        try {
                            plugin.repo().setMemberCount(gid, actual);
                        } catch (Exception e) {
                            plugin.getLogger().warning("修正成员数失败 " + gid + ": " + e.getMessage());
                        }
                    });
                }
            }
            if (g.leaderUuid() != null && !g.memberMap().containsKey(g.leaderUuid())) {
                issues.add("工会 " + g.name() + " 会长不在成员列表: " + g.leaderUuid());
            }
            for (UUID u : g.memberMap().keySet()) {
                if (!g.id().equals(memberIndex.get(u))) {
                    issues.add("成员未入索引: " + u + " @ " + g.name());
                    if (fix) {
                        memberIndex.put(u, g.id());
                    }
                }
            }
        }
        for (Map.Entry<UUID, String> e : memberIndex.entrySet()) {
            Guild g = guilds.get(e.getValue());
            if (g == null || !g.memberMap().containsKey(e.getKey())) {
                issues.add("孤立成员索引: " + e.getKey() + " -> " + e.getValue());
                if (fix) {
                    memberIndex.remove(e.getKey());
                }
            }
        }
        if (fix) {
            rebuildIndexes();
        }
        return issues;
    }

    // =====================================================================
    // 僵尸工会清理（实现见 GuildCleanup）
    // =====================================================================

    /** 找出当前符合“不活跃”判定、可被清理的工会（会访问 Redis，需异步调用）。 */
    public List<Guild> findInactiveGuilds() {
        return cleanupService.findInactiveGuilds();
    }

    /** 异步扫描不活跃工会；完成回调在主线程。 */
    public void findInactiveGuildsAsync(java.util.function.Consumer<List<Guild>> callback) {
        cleanupService.findInactiveGuildsAsync(callback);
    }

    /** 本服或其它子服是否有成员在线（跨服检查仅在 Redis 可用时进行）。 */
    public boolean anyMemberOnline(Guild g) {
        return cleanupService.anyMemberOnline(g);
    }

    /** 全服在线成员数（本服 + 其它子服，去重）。跨服检查会访问 Redis，请在异步线程调用。 */
    public int countNetworkOnline(Guild g) {
        return cleanupService.countNetworkOnline(g);
    }

        /** 自动清理入口（只能在主线程调用）。 */
    public void autoCleanup() {
        cleanupService.autoCleanup();
    }

    /** 与“清理不活跃工会”开关无关的历史数据保留任务；多服下用 Redis 保证每周期只跑一台。 */
    public void purgeHistoryAsync() {
        plugin.async(() -> {
            if (plugin.bus() != null
                    && !plugin.bus().acquireOnce("history-retention", 6L * 3600L)) {
                return;
            }
            cleanupService.purgeHistory();
        });
    }

    public void disband(Guild g, boolean broadcast) {
        disband(g, broadcast, GuildDisbandEvent.Cause.PLAYER);
    }

    public boolean disband(Guild g, boolean broadcast, GuildDisbandEvent.Cause cause) {
        if (g == null) {
            return false;
        }
        if (broadcast) announceGuild(g.id(), plugin.messages().component("disband-broadcast", "guild", g.name()), null);
        mutationVersion.incrementAndGet();
        pendingDisbands.add(g.id());
        guilds.remove(g.id());
        for (UUID u : g.memberMap().keySet()) {
            memberIndex.remove(u);
        }
        rebuildIndexes();
        plugin.async(() -> {
            try {
                plugin.repo().deleteGuild(g.id(), plugin.settings().warehouse.disbandRetentionDays);
                pendingDisbands.remove(g.id());
                plugin.broadcastGuildChange(g.id());
            } catch (Exception e) {
                // 保留在 pendingDisbands：后台自动重试，关服前 saveAllSync 还会再兜底一次。
                plugin.getLogger().warning("解散工会写库失败（将自动重试）: " + e.getMessage());
                scheduleDisbandRetry();
            }
        });
        if (plugin.guildChat() != null) plugin.guildChat().refresh();
        if (plugin.war() != null) plugin.war().onGuildDisbanded(g.id());
        // 释放仓库锁并清空仓库数据，避免锁残留导致同名新工会永远打不开
        if (plugin.warehouse() != null) {
            for (UUID u : g.memberMap().keySet()) {
                plugin.warehouse().kick(u);
            }
            plugin.warehouse().lock().release(g.id(), null);

        }
        // 清空该工会的头衔定义
        if (plugin.titles() != null) {
            plugin.titles().onGuildDisbanded(g.id());
        }
        // 清空该工会的商店上架
        if (plugin.shop() != null) {
            plugin.shop().onGuildDisbanded(g.id());
        }
        if (plugin.applications() != null) {
            plugin.applications().clearForGuild(g.id());
        }
        if (plugin.webhook() != null) {
            plugin.webhook().guildDisband(g, cause.name());
        }
        Bukkit.getPluginManager().callEvent(new GuildDisbandEvent(g, cause));
        return true;
    }

    // =====================================================================
    // 加入 / 邀请
    // =====================================================================

    public boolean join(Player player, Guild g, boolean viaInvite) {
        if (g == null) {
            plugin.messages().send(player, "guild-not-found", "name", "");
            return false;
        }
        if (isInGuild(player.getUniqueId())) {
            Guild cur = guildOf(player.getUniqueId());
            plugin.messages().send(player, "already-in-guild", "guild", cur == null ? "" : cur.name());
            return false;
        }
        if (!viaInvite && !g.open()) {
            plugin.messages().send(player, "join-closed", "guild", g.name());
            return false;
        }
        if (g.memberCount() >= conf().memberLimit(g.level())) {
            plugin.messages().send(player, "join-full", "guild", g.name());
            return false;
        }

        long now = System.currentTimeMillis();
        mutationVersion.incrementAndGet();
        GuildMember m = new GuildMember(player.getUniqueId(), player.getName(), g.id(), GuildRank.MEMBER, now, 0, 0, 0);
        g.putMember(m);
        memberIndex.put(player.getUniqueId(), g.id());
        inviteService.clear(player.getUniqueId());

        plugin.async(() -> {
            try {
                if (!plugin.repo().insertMemberAndIncrement(m, conf().memberLimit(g.level()))) {
                    rollbackJoin(player, g, "already-in-guild");
                    return;
                }
                plugin.broadcastMemberChange(player.getUniqueId(), g.id());
                plugin.broadcastGuildChange(g.id());
                plugin.sync(() -> {
                    plugin.messages().send(player, viaInvite ? "accept-success" : "join-success", "guild", g.name());
                    announceGuild(g.id(), plugin.messages().component(viaInvite ? "accept-notify-members" : "join-notify-members", "player", player.getName()), player.getUniqueId());
                    refreshLuckPerms(player);
                    if (plugin.applications() != null) {
                        plugin.applications().clearForPlayer(player.getUniqueId());
                    }
                    Bukkit.getPluginManager().callEvent(new GuildJoinEvent(g, player, viaInvite));
                });
            } catch (Exception e) {
                plugin.getLogger().warning("加入工会写库失败: " + e.getMessage());
                rollbackJoin(player, g, "operation-failed");
            }
        });

        return true;
    }

    private void rollbackJoin(Player player, Guild guild, String message) {
        plugin.sync(() -> {
            guild.removeMember(player.getUniqueId());
            memberIndex.remove(player.getUniqueId(), guild.id());
            plugin.guilds().reloadGuild(guild.id());
            plugin.messages().send(player, message, "guild", guild.name());
        });
    }

    // =====================================================================
    // 邀请（实现见 GuildInvites）
    // =====================================================================

    public void invite(Player actor, Guild g, String targetName) {
        inviteService.invite(actor, g, targetName);
    }

    /** 收到跨服邀请时调用（在目标服的本地内存登记）。 */
    public void receiveRemoteInvite(UUID target, String guildId, String guildName) {
        inviteService.receiveRemoteInvite(target, guildId, guildName);
    }

    public boolean accept(Player player, String guildName) {
        return inviteService.accept(player, guildName);
    }

    public void deny(Player player, String guildName) {
        inviteService.deny(player, guildName);
    }

    /** 玩家当前待处理的入会邀请（一玩家最多一条，供 GUI 展示）。 */
    public record PendingInvite(String guildId, String guildName, long expiresAt) { }

    /**
     * 列出玩家当前仍有效的入会邀请。
     *
     * <p>邀请只存于内存且按玩家去重，这里是 GUI 唯一可读取的入口，
     * 避免玩家只能对着聊天里的 {@code /guild accept <工会>} 手动输入。</p>
     */
    public List<PendingInvite> pendingInvites(UUID uuid) {
        return inviteService.pendingInvites(uuid);
    }

    // =====================================================================
    // 退出 / 踢人 / 职位
    // =====================================================================

    public boolean leave(Player player) {
        Guild g = guildOf(player.getUniqueId());
        if (g == null) {
            plugin.messages().send(player, "not-in-guild");
            return false;
        }
        GuildMember m = g.member(player.getUniqueId());
        if (m != null && m.rank() == GuildRank.LEADER) {
            plugin.messages().send(player, "leave-leader-denied");
            return false;
        }
        removeMember(g, player.getUniqueId());
        plugin.messages().send(player, "leave-success", "guild", g.name());
        notifyGuild(g.id(), plugin.messages().component("leave-notify-members", "player", player.getName()), player.getUniqueId());
        Bukkit.getPluginManager().callEvent(new GuildLeaveEvent(g, player, GuildLeaveEvent.Cause.QUIT));
        return true;
    }

    public boolean kick(Player actor, Guild g, UUID targetId, String targetName) {
        if (actor.getUniqueId().equals(targetId)) {
            plugin.messages().send(actor, "self-target");
            return false;
        }
        GuildMember actorM = g.member(actor.getUniqueId());
        GuildMember targetM = g.member(targetId);
        if (targetM == null) {
            plugin.messages().send(actor, "target-not-in-guild");
            return false;
        }
        if (targetM.rank() == GuildRank.LEADER) {
            plugin.messages().send(actor, "kick-leader-denied");
            return false;
        }
        boolean officerAllowed = actorM != null && actorM.rank() == GuildRank.OFFICER && conf().officerKick;
        boolean leader = actorM != null && actorM.rank() == GuildRank.LEADER;
        if (!leader && !officerAllowed) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        if (!leader && targetM.rank().atLeast(actorM.rank())) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        removeMember(g, targetId);
        plugin.messages().send(actor, "kick-success", "player", targetName);
        Player tp = plugin.player(targetId);
        if (tp != null) {
            plugin.messages().send(tp, "kick-notify", "guild", g.name());
            Bukkit.getPluginManager().callEvent(new GuildLeaveEvent(g, tp, GuildLeaveEvent.Cause.KICK));
        }
        return true;
    }

    private void refreshLuckPerms(Player player) {
        if (player != null && plugin.luckPerms() != null) {
            plugin.luckPerms().refresh(player);
        }
    }

    private void removeMember(Guild g, UUID uuid) {
        mutationVersion.incrementAndGet();
        refreshLuckPerms(plugin.player(uuid));
        GuildMember removed = g.member(uuid);
        if (removed == null) {
            // 并发退会/踢人已经处理过：此时再按“当前时间”删库会误伤刚重入会的新行。
            return;
        }
        long joinedAt = removed.joinedAt();
        MemberRemoval pendingRemoval = new MemberRemoval(g.id(), joinedAt);
        pendingMemberRemovals.put(uuid, pendingRemoval);
        g.removeMember(uuid);
        memberIndex.remove(uuid);
        if (plugin.guildChat() != null) plugin.guildChat().refresh();
        // 若该成员正开着工会仓库，先落库并关掉，避免退会后继续操作
        if (plugin.warehouse() != null) {
            plugin.warehouse().kick(uuid);
        }
        // 退会/被踢：卸下固定头衔
        if (plugin.titles() != null) {
            plugin.titles().onMemberRemoved(uuid);
        }
        // 若正处于工会战，先把该玩家从战局里摘出来，避免继续上 BossBar / 领参赛奖励
        if (plugin.war() != null) {
            plugin.war().onMemberRemoved(uuid, g.id());
        }
        plugin.async(() -> {
            try {
                if (!plugin.repo().removeMember(uuid, g.id(), joinedAt)) {
                    plugin.getLogger().info("成员关系已变更，跳过旧退会写入: " + uuid);
                    pendingMemberRemovals.remove(uuid, pendingRemoval);
                    return;
                }
                pendingMemberRemovals.remove(uuid, pendingRemoval);
                plugin.broadcastMemberChange(uuid, g.id());
                plugin.broadcastGuildChange(g.id());
            } catch (Exception e) {
                // 保留待删除记录并在后台重试，关服 saveAllSync 再补一次；不要留下幽灵成员。
                plugin.getLogger().warning("移除成员写库失败（已排队重试）: " + e.getMessage());
                scheduleMemberRemovalRetry();
            }
        });
    }

    public boolean promote(Player actor, Guild g, UUID targetId, String targetName) {
        if (actor.getUniqueId().equals(targetId)) {
            plugin.messages().send(actor, "self-target");
            return false;
        }
        GuildMember actorM = g.member(actor.getUniqueId());
        GuildMember targetM = g.member(targetId);
        if (actorM == null || actorM.rank() != GuildRank.LEADER) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        if (targetM == null) {
            plugin.messages().send(actor, "target-not-in-guild");
            return false;
        }
        if (targetM.rank() == GuildRank.OFFICER) {
            // 已是官员：再提升即转让会长，交给 transfer 处理
            return transfer(actor, g, targetId, targetName);
        }
        targetM.rank(GuildRank.OFFICER);
        saveMember(targetM);
        refreshLuckPerms(plugin.player(targetId));
        notifyTitleChanged(targetId);
        plugin.messages().send(actor, "promote-success", "player", targetName, "rank", GuildRank.OFFICER.display());
        notifyMember(targetId, plugin.messages().component("promote-notify", "rank", GuildRank.OFFICER.display()));
        return true;
    }

    public boolean demote(Player actor, Guild g, UUID targetId, String targetName) {
        if (actor.getUniqueId().equals(targetId)) {
            plugin.messages().send(actor, "self-target");
            return false;
        }
        GuildMember actorM = g.member(actor.getUniqueId());
        GuildMember targetM = g.member(targetId);
        if (actorM == null || actorM.rank() != GuildRank.LEADER) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        if (targetM == null) {
            plugin.messages().send(actor, "target-not-in-guild");
            return false;
        }
        if (targetM.rank() != GuildRank.OFFICER) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        targetM.rank(GuildRank.MEMBER);
        saveMember(targetM);
        refreshLuckPerms(plugin.player(targetId));
        notifyTitleChanged(targetId);
        plugin.messages().send(actor, "demote-success", "player", targetName, "rank", GuildRank.MEMBER.display());
        notifyMember(targetId, plugin.messages().component("promote-notify", "rank", GuildRank.MEMBER.display()));
        return true;
    }

    public boolean transfer(Player actor, Guild g, UUID targetId, String targetName) {
        if (actor.getUniqueId().equals(targetId)) {
            plugin.messages().send(actor, "self-target");
            return false;
        }
        GuildMember actorM = g.member(actor.getUniqueId());
        GuildMember targetM = g.member(targetId);
        if (actorM == null || actorM.rank() != GuildRank.LEADER) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        if (targetM == null) {
            plugin.messages().send(actor, "target-not-in-guild");
            return false;
        }
        if (!transfers.add(g.id())) {
            plugin.messages().send(actor, "operation-busy");
            return false;
        }
        UUID oldLeaderId = actor.getUniqueId();
        plugin.async(() -> {
            boolean ok;
            try {
                // 工会 leader 列与两名成员 rank 同一事务：不会出现“新会长没权限”的分裂状态。
                ok = plugin.repo().transferLeader(g.id(), oldLeaderId, targetId, targetName);
            } catch (Exception e) {
                plugin.getLogger().warning("会长转让写库失败: " + e.getMessage());
                ok = false;
            }
            boolean success = ok;
            plugin.sync(() -> {
                transfers.remove(g.id());
                if (!success) {
                    plugin.messages().send(actor, "transfer-failed");
                    return;
                }
                // 写库成功后再改内存，避免主线程先显示成功、后台却写失败。
                GuildMember currentActor = g.member(oldLeaderId);
                GuildMember currentTarget = g.member(targetId);
                if (currentActor == null || currentTarget == null) {
                    plugin.getLogger().warning("会长转让完成但内存成员已变化，请检查工会 " + g.id());
                    plugin.broadcastGuildChange(g.id());
                    return;
                }
                currentActor.rank(GuildRank.OFFICER);
                currentTarget.rank(GuildRank.LEADER);
                g.leaderUuid(targetId);
                g.leaderName(targetName);
                refreshLuckPerms(plugin.player(oldLeaderId));
                refreshLuckPerms(plugin.player(targetId));
                notifyTitleChanged(oldLeaderId);
                notifyTitleChanged(targetId);
                plugin.messages().send(actor, "transfer-success", "player", targetName);
                notifyMember(targetId, plugin.messages().component("transfer-notify", "guild", g.name()));
                plugin.broadcastGuildChange(g.id());
            });
        });
        return true;
    }

    /** 异步保存成员数据（供本模块与工会战模块共用）。 */
    public void saveMemberAsync(GuildMember m) {
        plugin.async(() -> {
            try {
                plugin.repo().updateMember(m);
            } catch (Exception e) {
                plugin.getLogger().warning("保存成员失败: " + e.getMessage());
            }
        });
    }

    private void saveMember(GuildMember m) {
        saveMemberAsync(m);
    }

    /** 职位变化后刷新 PlayerTitle 展示：工会称号里的自动职位头衔（成员/副会长/会长）会变。 */
    private void notifyTitleChanged(UUID uuid) {
        if (plugin.titles() != null) {
            plugin.titles().onRankChanged(uuid);
        }
    }

    public void saveGuild(Guild g) {
        saveGuild(g, null);
    }

    /** 带写库结果回调的保存；回调在主线程执行，参数为是否真正写入成功。 */
    public void saveGuild(Guild g, java.util.function.Consumer<Boolean> done) {
        mutationVersion.incrementAndGet();
        g.touchActive();
        plugin.async(() -> {
            boolean ok = false;
            // 同一实例的保存串行化：后一次必须基于前一次成功后的 updated_at。
            synchronized (g) {
                try {
                    if (!plugin.repo().saveGuild(g, g.updatedAt())) {
                        plugin.getLogger().warning("工会保存被更新版本拒绝，回读最新数据: " + g.id());
                        reloadGuild(g.id());
                    } else {
                        plugin.broadcastGuildChange(g.id());
                        ok = true;
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning("保存工会失败: " + e.getMessage());
                }
            }
            if (done != null) {
                final boolean saved = ok;
                plugin.sync(() -> done.accept(saved));
            }
        });
    }

    /** 原子记录工会战胜/负；内存先更新给菜单即时反馈，数据库只做增量。 */
    public void recordWarResult(Guild g, boolean win) {
        if (g == null) {
            return;
        }
        if (win) {
            g.wins(g.wins() + 1);
        } else {
            g.losses(g.losses() + 1);
        }
        plugin.async(() -> {
            try {
                if (!plugin.repo().addWarResult(g.id(), win)) {
                    plugin.getLogger().warning("记录工会战结果失败（工会不存在）: " + g.id());
                    return;
                }
                plugin.broadcastGuildChange(g.id());
            } catch (Exception e) {
                plugin.getLogger().warning("记录工会战结果失败: " + e.getMessage());
            }
        });
    }

    /** 公告/简介列宽上限（与建表 VARCHAR(255) 一致）。 */
    public static final int TEXT_FIELD_MAX = 255;

    /** 改名字冷却记录：guildId -> 上次改名时间。 */
    private final Map<String, Long> lastRename = new ConcurrentHashMap<>();

    /** 距下次可改名还需多少秒；0 = 可改名。 */
    public long renameCooldownLeft(String guildId) {
        int cd = conf().renameCooldownSeconds;
        if (cd <= 0) {
            return 0;
        }
        long last = lastRename.getOrDefault(guildId, 0L);
        long left = (last + cd * 1000L) - System.currentTimeMillis();
        return Math.max(0, (left + 999) / 1000);
    }

    /**
     * 改工会名称。仅会长可执行，需改名字开关打开。
     * <p>标签不再由玩家填写：改名后按新名称自动重新生成。</p>
     *
     * @param newTag 已废弃，忽略（保留参数只为兼容旧调用方）
     * @return true 表示已提交（异步写库完成后发消息）
     */
    public boolean rename(Player actor, Guild g, String newName, String newTag) {
        GuildSettings c = conf();
        if (!c.renameEnabled) {
            plugin.messages().send(actor, "rename-disabled");
            return false;
        }
        GuildMember m = g.member(actor.getUniqueId());
        if (m == null) {
            plugin.messages().send(actor, "not-in-guild");
            return false;
        }
        if (m.rank() != GuildRank.LEADER) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        long left = renameCooldownLeft(g.id());
        if (left > 0) {
            plugin.messages().send(actor, "rename-cooldown", "seconds", left);
            return false;
        }
        return applyRename(actor, g, newName, c.renameCost, true, false,
                c.nameAllowColors && actor.hasPermission(PERMISSION_NAME_COLORS));
    }

    /**
     * 管理员改名：绕开开关、冷却、费用与「仅会长」限制（仍会校验名称合法性）。
     * 供 {@code /guildadmin} 与后台 GUI 使用。
     *
     * @param newTag 已废弃，忽略（标签始终按名称自动生成）
     */
    public boolean adminRename(org.bukkit.command.CommandSender actor, Guild g, String newName, String newTag) {
        // 管理改名视为已获授权：只受全局 allow-colors 开关限制，不再要求 liuguild.name.color。
        return applyRename(actor, g, newName, 0, false, true, conf().nameAllowColors);
    }

    private boolean applyRename(org.bukkit.command.CommandSender actor, Guild g, String newName,
                                double cost, boolean checkEconomy, boolean admin, boolean colorsAllowed) {
        GuildSettings c = conf();
        String rawName = newName == null ? "" : newName.strip();
        String cleanName = Text.clean(rawName);
        if (!colorsAllowed && Text.hasLegacyCode(rawName)) {
            plugin.messages().send(actor, c.nameAllowColors ? "name-color-no-permission" : "create-name-invalid",
                    "min", c.nameMin, "max", c.nameMax);
            return false;
        }
        if (!validGuildName(rawName, cleanName, c, colorsAllowed)) {
            plugin.messages().send(actor, "create-name-invalid", "min", c.nameMin, "max", c.nameMax);
            return false;
        }
        String oldName = g.name();
        // 完全相同的原始名才是「同名」；只改颜色代码（纯文本相同）应当允许，方便工会重新上色。
        if (rawName.equals(oldName)) {
            plugin.messages().send(actor, "rename-same");
            return false;
        }

        // 标签自动跟随名称重新生成，不再接受玩家输入。
        String newTag = autoTag(cleanName, c, g);
        String normName = cleanName.toLowerCase(Locale.ROOT);
        String normTag = newTag.toLowerCase(Locale.ROOT);
        String nameOwner = nameIndex.get(normName);
        if ((nameOwner != null && !nameOwner.equals(g.id())) || !pendingNames.add(normName)) {
            plugin.messages().send(actor, "create-name-taken", "name", rawName);
            return false;
        }
        pendingTags.add(normTag);

        if (cost > 0 && checkEconomy && !plugin.economy().available()) {
            plugin.messages().send(actor, "rename-no-economy");
            pendingNames.remove(normName);
            pendingTags.remove(normTag);
            return false;
        }
        Runnable apply = () -> {
            String oldTag = g.tag();
            g.name(rawName);
            g.tag(newTag);
            rebuildIndexes();
            lastRename.put(g.id(), System.currentTimeMillis());
            final String actorName = actor.getName();

            plugin.async(() -> {
                boolean ok;
                try {
                    ok = !plugin.repo().nameOrTagTaken(cleanName, newTag, g.id());
                    if (ok) {
                        synchronized (g) { ok = plugin.repo().saveGuild(g, g.updatedAt()); }
                    }
                } catch (Exception e) {
                    ok = false;
                    plugin.getLogger().warning("工会改名写库失败: " + e.getMessage());
                }
                final boolean success = ok;
                plugin.sync(() -> {
                    pendingNames.remove(normName);
                    pendingTags.remove(normTag);
                    if (success) {
                        plugin.broadcastGuildChange(g.id());
                        if (plugin.audit() != null) {
                            plugin.audit().record(g.id(), actor instanceof Player p ? p.getUniqueId() : null,
                                    actorName, admin ? "admin.rename" : "guild.rename", null, 0,
                                    oldName + " -> " + rawName);
                        }
                        plugin.messages().send(actor, "rename-success", "old", oldName, "guild", rawName);
                        plugin.guilds().notifyGuild(g.id(), plugin.messages().component("rename-broadcast",
                                "player", actorName, "old", oldName, "guild", rawName), null);
                        // 称号名里的 %liuguild_name% 下次渲染会自动变，但 Tab 前缀由 PlayerScoreboard
                        // 缓存，需要让 PlayerTitle 重新读取并刷新在线成员。
                        if (plugin.guildNameTitle() != null) {
                            plugin.guildNameTitle().onGuildRenamed(g);
                        }
                    } else {
                        // 回滚内存中的名字与自动生成的标签
                        g.name(oldName);
                        g.tag(oldTag);
                        rebuildIndexes();
                        lastRename.remove(g.id());
                        if (cost > 0 && actor instanceof Player refundTo) {
                            refundChange(refundTo, cost, "rename/" + g.id());
                        }
                        plugin.messages().send(actor, "create-name-taken", "name", rawName);
                    }
                });
            });
        };
        if (cost <= 0 || !checkEconomy) {
            apply.run();
            return true;
        }
        Runnable release = () -> {
            pendingNames.remove(normName);
            pendingTags.remove(normTag);
        };
        if (!(actor instanceof Player payer)) {
            release.run();
            plugin.messages().send(actor, "players-only");
            return false;
        }
        return payForChange(payer, cost, "rename/" + g.id(), () -> {
            GuildMember member = g.member(payer.getUniqueId());
            return guilds.get(g.id()) == g && oldName.equals(g.name()) && member != null
                    && member.rank() == GuildRank.LEADER;
        }, release, "rename-cost-missing", apply);
    }

    /**
     * 名称是否合法：允许颜色代码时按去色文本判断长度；原始文本受数据库列 {@code VARCHAR(64)} 限制。
     * MiniMessage 尖括号/反斜杠/控制字符一律拒绝，避免经 PAPI 注入到其它插件。
     *
     * @param allowColors 是否允许颜色代码（全局开关开启且调用者有权限）
     */
    private boolean validGuildName(String rawName, String cleanName, GuildSettings c, boolean allowColors) {
        return Text.isGuildNameAllowed(rawName, allowColors)
                && cleanName.length() >= c.nameMin
                && cleanName.length() <= c.nameMax
                && rawName.length() <= NAME_RAW_MAX;
    }

    /** 按（去色后的）名称自动生成唯一标签；except 用于改名时释放自身旧标签。 */
    private String autoTag(String cleanName, GuildSettings c, Guild except) {
        java.util.Set<String> used = new java.util.HashSet<>(tagIndex.keySet());
        if (except != null && except.tag() != null) {
            used.remove(except.tag().toLowerCase(Locale.ROOT));
        }
        return com.liu.liuguild.util.Strings.uniqueTag(cleanName, c.tagMin, c.tagMax, used,
                cand -> pendingTags.contains(cand.toLowerCase(Locale.ROOT)));
    }

    /** 设置公告；长度为 0 时清空。超长返回 false 并提示。 */
    public boolean setNotice(Player actor, Guild g, String value) {
        String v = value == null ? "" : value;
        if (v.length() > TEXT_FIELD_MAX) {
            plugin.messages().send(actor, "input-too-long", "max", TEXT_FIELD_MAX);
            return false;
        }
        if (!Text.isValidMini(v)) {
            plugin.messages().send(actor, "input-format-invalid");
            return false;
        }
        g.notice(v);
        saveGuild(g);
        plugin.messages().send(actor, "set-notice");
        return true;
    }

    /** 设置简介；长度为 0 时清空。超长返回 false 并提示。 */
    public boolean setDescription(Player actor, Guild g, String value) {
        String v = value == null ? "" : value;
        if (v.length() > TEXT_FIELD_MAX) {
            plugin.messages().send(actor, "input-too-long", "max", TEXT_FIELD_MAX);
            return false;
        }
        if (!Text.isValidMini(v)) {
            plugin.messages().send(actor, "input-format-invalid");
            return false;
        }
        g.description(v);
        saveGuild(g);
        plugin.messages().send(actor, "set-desc");
        return true;
    }

    // =====================================================================
    // 设置
    // =====================================================================

    /** 更换工会图标（需权限与费用）。 */
    public boolean setIcon(Player actor, Guild g, String iconId) {
        GuildMember m = g.member(actor.getUniqueId());
        if (m == null) {
            plugin.messages().send(actor, "not-in-guild");
            return false;
        }
        if (m.rank() != GuildRank.LEADER && !(m.rank() == GuildRank.OFFICER && conf().officerSetNotice)) {
            plugin.messages().send(actor, "no-permission-rank");
            return false;
        }
        IconDef def = plugin.settings().icons.icon(iconId);
        if (def == null) {
            plugin.messages().send(actor, "set-failed");
            return false;
        }
        if (!def.hasPermission(actor)) {
            plugin.messages().send(actor, "no-permission");
            return false;
        }
        // 已经是当前图标：不重复扣费、不写库（GUI 会把当前图标也列出来，误点不该花钱）。
        if (iconId.equals(g.icon())) {
            plugin.messages().send(actor, "set-icon-same");
            return false;
        }
        double cost = conf().iconChangeCost;
        if (cost > 0 && !plugin.economy().has(actor, cost)) {
            plugin.messages().send(actor, "set-icon-cost-missing", "cost", plugin.economy().format(cost));
            return false;
        }
        String oldIcon = g.icon();
        return payForChange(actor, cost, "icon/" + g.id(), () -> {
            var member = g.member(actor.getUniqueId());
            return guilds.get(g.id()) == g && java.util.Objects.equals(oldIcon, g.icon()) && member != null
                    && (member.rank() == GuildRank.LEADER || member.rank() == GuildRank.OFFICER && conf().officerSetNotice);
        }, () -> {}, "set-icon-cost-missing", () -> {
            g.icon(iconId);
            saveGuild(g, saved -> {
                if (saved) {
                    plugin.messages().send(actor, "set-icon", "icon", def.display);
                    return;
                }
                // 落库失败必须恢复旧图标并退款，否则玩家付了钱却什么都没得到。
                g.icon(oldIcon);
                if (cost > 0) refundChange(actor, cost, "icon/" + g.id());
                plugin.messages().send(actor, "set-icon-failed");
            });
        });
    }

    /** 同工会成员是否允许互相攻击；未单独设置时回退 guild.yml 的 friendly-fire。 */
    public boolean allowsMemberPvp(Guild g) {
        if (g == null) {
            return false;
        }
        Boolean value = g.memberPvp();
        return value == null ? conf().friendlyFire : value;
    }

    /** 切换本工会成员 PvP；需要会长或具备设置权限的官员。 */
    public boolean toggleMemberPvp(Player actor, Guild g) {
        if (g == null || !canManageSettings(actor, g)) {
            return false;
        }
        boolean next = !allowsMemberPvp(g);
        g.memberPvp(next);
        saveGuild(g);
        plugin.messages().send(actor, "set-pvp", "value", next ? "开启" : "关闭");
        return true;
    }

    public boolean canManageSettings(Player actor, Guild g) {
        GuildMember m = g.member(actor.getUniqueId());
        if (m == null) {
            plugin.messages().send(actor, "not-in-guild");
            return false;
        }
        if (m.rank() == GuildRank.LEADER) {
            return true;
        }
        if (m.rank() == GuildRank.OFFICER && conf().officerSetNotice) {
            return true;
        }
        plugin.messages().send(actor, "no-permission-rank");
        return false;
    }

    // =====================================================================
    // 银行 / 点数
    // =====================================================================

    public boolean deposit(Player player, Guild g, double amount) {
        if (!bankAccess(player, g, amount)) return false;
        long credited = (long) Math.floor(amount * (1 - conf().bankDepositTaxPercent / 100.0));
        if (credited <= 0) {
            plugin.messages().send(player, "input-invalid-number");
            return false;
        }
        submitBank(player, g, (long) amount, credited);
        return true;
    }

    public boolean withdraw(Player player, Guild g, double amount) {
        if (!bankAccess(player, g, amount)) return false;
        submitBank(player, g, (long) amount, -(long) amount);
        return true;
    }

    private void submitBank(Player player, Guild g, long amount, long delta) {
        boolean deposit = delta > 0;
        plugin.payments().submit(player, g.id(), deposit ? "DEPOSIT" : "WITHDRAW", "MONEY", amount,
                delta, c -> plugin.repo().addBank(c, g.id(), delta), result -> {
            if (result == PaymentService.Result.SUCCESS) {
                Guild cached = guild(g.id());
                if (cached != null) {
                    long balance = cached.bank();
                    cached.bank(delta > 0 && balance > Long.MAX_VALUE - delta
                            ? Long.MAX_VALUE : Math.max(0, balance + delta));
                    GuildMember member = cached.member(player.getUniqueId());
                    if (deposit && member != null) { member.addContributed(delta); saveMember(member); }
                }
                bankCompleted(player, g, Math.abs(delta), deposit);
            } else {
                plugin.messages().send(player, switch (result) {
                    case DECLINED -> deposit ? "bank-money-insufficient" : "bank-insufficient";
                    case REVIEW -> "payment-review";
                    default -> "bank-transaction-failed";
                });
            }
            reloadGuild(g.id());
            plugin.broadcastGuildChange(g.id());
        });
    }

    private boolean bankAccess(Player player, Guild g, double amount) {
        if (!conf().bankEnabled) { plugin.messages().send(player, "bank-disabled"); return false; }
        if (g == null || !g.id().equals(memberIndex.get(player.getUniqueId()))) {
            plugin.messages().send(player, "not-in-guild"); return false;
        }
        if (plugin.economy() == null || !plugin.economy().available()) {
            plugin.messages().send(player, "bank-economy-unavailable"); return false;
        }
        if (!Double.isFinite(amount) || amount < 1 || amount >= Long.MAX_VALUE || amount != Math.floor(amount)) {
            plugin.messages().send(player, "input-invalid-number"); return false;
        }
        return true;
    }

    /** Atomic Vault-bank balance mutation; DB is authoritative. Never await on the server thread. */
    public java.util.concurrent.CompletableFuture<Boolean> changeBank(String guildId, long delta) {
        java.util.concurrent.CompletableFuture<Boolean> result = new java.util.concurrent.CompletableFuture<>();
        plugin.async(() -> {
            try {
                boolean changed = plugin.repo().addBank(guildId, delta);
                if (changed) {
                    plugin.sync(() -> {
                        Guild cached = guild(guildId);
                        if (cached != null) {
                            long balance = cached.bank();
                            cached.bank(delta > 0 && balance > Long.MAX_VALUE - delta ? Long.MAX_VALUE
                                    : Math.max(0, balance + delta));
                        }
                        plugin.broadcastGuildChange(guildId);
                        result.complete(true);
                        reloadGuild(guildId);
                    });
                } else result.complete(false);
            } catch (Exception e) { result.completeExceptionally(e); }
        });
        return result;
    }

    private void bankCompleted(Player player, Guild original, long amount, boolean deposit) {
        Guild g = guild(original.id());
        if (g == null) g = original;
        plugin.messages().send(player, deposit ? "bank-deposit" : "bank-withdraw",
                "amount", plugin.economy().format(amount), "balance", plugin.economy().format(g.bank()));
        announceGuild(g.id(), plugin.messages().component("bank-notify", "player", player.getName(),
                "action", deposit ? "存入" : "取出", "amount", plugin.economy().format(amount)), player.getUniqueId());
        Bukkit.getPluginManager().callEvent(new GuildBankEvent(g, player,
                deposit ? GuildBankEvent.Action.DEPOSIT : GuildBankEvent.Action.WITHDRAW, amount, g.bank()));
        if (plugin.audit() != null) {
            plugin.audit().record(g.id(), player.getUniqueId(), player.getName(),
                    deposit ? "bank.deposit" : "bank.withdraw", null, amount,
                    "balance=" + g.bank());
        }
    }

    /**
     * 增减工会点数（工会资金）。
     *
     * <p>点数与银行一样只通过数据库原子 UPDATE 写入（{@code saveGuild} 不再写 points），
     * 否则仓库购买/升级等原子扣费会被并发的整行保存覆盖回去（假扣费）。
     * 写入成功后回读数据库刷新缓存，并按新点数重算等级。</p>
     */
    public void addPoints(Guild g, long delta) {
        if (g == null || delta == 0) {
            return;
        }
        String id = g.id();
        plugin.async(() -> {
            try {
                plugin.repo().addPoints(id, delta);
            } catch (Exception e) {
                plugin.getLogger().warning("更新工会点数失败: " + e.getMessage());
            }
            pullPoints(id, true);
        });
    }

    /** 从数据库回读点数并刷新缓存；{@code recompute} = 按新点数重算等级。 */
    private void pullPoints(String guildId, boolean recompute) {
        long points;
        try {
            points = plugin.repo().loadPoints(guildId);
        } catch (Exception e) {
            return;
        }
        // 等级只增不减：在异步线程算好目标并以原子「只升」UPDATE 落库，
        // 避免两台子服并发加点时，较旧的等级被整行保存写回退。
        int raised = -1;
        if (recompute) {
            Guild cached = guild(guildId);
            int oldLevel = cached == null ? 1 : cached.level();
            int target = levelForPoints(points);
            if (target > oldLevel) {
                try {
                    if (plugin.repo().raiseLevel(guildId, target)) {
                        raised = target;
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning("更新工会等级失败: " + e.getMessage());
                }
            }
        }
        final int newLevel = raised;
        plugin.sync(() -> {
            Guild cached = guild(guildId);
            if (cached == null) {
                return;
            }
            cached.points(points);
            if (newLevel > cached.level()) {
                int old = cached.level();
                cached.level(newLevel);
                Bukkit.getPluginManager().callEvent(new GuildLevelUpEvent(cached, old, newLevel));
                if (plugin.webhook() != null) {
                    plugin.webhook().guildLevelUp(cached, old, newLevel);
                }
                notifyGuild(guildId, plugin.messages().component("guild-level-up",
                        "guild", cached.name(), "level", newLevel), null);
            }
        });
    }

    // =====================================================================
    // 带每日上限的工会资金（工会战 / 在线活跃）
    // =====================================================================

    /** 工会战奖励（带每日上限）；返回预计发放额（用于展示），实际以数据库原子判定为准。 */
    public long grantWarFunds(Guild g, long nominal, long dailyCap) {
        return grantDailyCapped(g, nominal, dailyCap, true);
    }

    /** 玩家在线活跃奖励（每日上限来自 guild.activity.daily-cap）。 */
    public long grantActivityFunds(Guild g, long nominal) {
        return grantDailyCapped(g, nominal, conf().activityDailyCap, false);
    }

    /** 某工会当日已通过工会战 / 在线活跃获得的工会资金（用于展示/占位符）。 */
    public long dailyEarned(Guild g, boolean war) {
        if (g == null) {
            return 0;
        }
        long day = com.liu.liuguild.util.TimeUtil.todayEpochDay();
        return war ? (g.warFundsDay() == day ? g.warFundsEarned() : 0)
                : (g.activityDay() == day ? g.activityEarned() : 0);
    }

    /**
     * 发放带每日上限的工会资金。
     *
     * <p>先按本地缓存算出发放额（用于即时展示，并保证同一 tick 内多次发放也受上限约束），
     * 再异步用数据库的原子「读-算-乐观锁写」落库，多台子服并发也不会超发；
     * 写入后回读点数与每日计数校正缓存。</p>
     */
    public long grantDailyCapped(Guild g, long nominal, long dailyCap, boolean war) {
        if (g == null || nominal <= 0) {
            return 0;
        }
        long day = com.liu.liuguild.util.TimeUtil.todayEpochDay();
        long used = war ? (g.warFundsDay() == day ? g.warFundsEarned() : 0)
                : (g.activityDay() == day ? g.activityEarned() : 0);
        long granted = dailyCap <= 0 ? nominal : Math.min(nominal, Math.max(0, dailyCap - used));
        if (granted <= 0) {
            return 0;
        }
        // 乐观累加：同一 tick 内多次发放也受上限约束
        if (war) {
            g.warFundsDay(day);
            g.warFundsEarned(used + granted);
        } else {
            g.activityDay(day);
            g.activityEarned(used + granted);
        }
        final String id = g.id();
        final long amount = granted;
        plugin.async(() -> {
            try {
                plugin.repo().grantDailyCapped(id, amount, day, dailyCap, war);
            } catch (Exception e) {
                plugin.getLogger().warning("发放每日上限工会资金失败: " + e.getMessage());
            }
            plugin.broadcastGuildChange(id);
            pullPoints(id, true);
            pullDaily(id);
        });
        return granted;
    }

    /** 从数据库回读每日计数并校正缓存。 */
    private void pullDaily(String guildId) {
        long[] d;
        try {
            d = plugin.repo().loadDailyFunds(guildId);
        } catch (Exception e) {
            return;
        }
        plugin.sync(() -> {
            Guild cached = guild(guildId);
            if (cached == null) {
                return;
            }
            cached.warFundsDay(d[0]);
            cached.warFundsEarned(d[1]);
            cached.activityDay(d[2]);
            cached.activityEarned(d[3]);
        });
    }

    /**
     * 每日工会签到：以本地自然日为准，连续签到获得额外工会资金。
     */
    public void checkin(Player player) {
        if (player == null) {
            return;
        }
        Guild g = guildOf(player.getUniqueId());
        if (g == null) {
            plugin.messages().send(player, "not-in-guild");
            return;
        }
        GuildSettings c = conf();
        if (!c.checkinEnabled) {
            plugin.messages().send(player, "checkin-disabled");
            return;
        }
        GuildMember m = g.member(player.getUniqueId());
        if (m == null) {
            plugin.messages().send(player, "not-in-guild");
            return;
        }
        long today = com.liu.liuguild.util.TimeUtil.todayEpochDay();
        if (GuildSettings.alreadyCheckedIn(today, m.lastCheckin())) {
            plugin.messages().send(player, "checkin-already");
            return;
        }

        // ---- 先扣费：任一费用不足则直接返回，不消耗签到次数也不发奖励 ----
        if (c.checkinCost > 0) {
            if (!plugin.economy().available()) {
                plugin.messages().send(player, "checkin-no-economy");
                return;
            }
            if (!plugin.economy().has(player, c.checkinCost)) {
                plugin.messages().send(player, "checkin-cost-missing",
                        "cost", plugin.economy().format(c.checkinCost));
                return;
            }
        }
        if (c.checkinGuildCost > 0 && g.points() < c.checkinGuildCost) {
            plugin.messages().send(player, "checkin-guild-cost-missing",
                    "cost", String.valueOf(c.checkinGuildCost), "guild", g.name());
            return;
        }
        if (!Double.isFinite(c.checkinCost) || !Double.isFinite(c.checkinMoney)) {
            plugin.messages().send(player, "funds-failed");
            return;
        }
        if (!checkingIn.add(player.getUniqueId())) {
            plugin.messages().send(player, "checkin-in-progress");
            return;
        }
        var attempt = new CheckinLedger.Attempt(UUID.randomUUID(), plugin.serverId(), player.getUniqueId(),
                g.id(), today, c.checkinCost, c.checkinMoney);
        var ledger = new CheckinLedger(plugin.db());
        int streak = GuildSettings.nextStreak(today, m.lastCheckin(), m.checkinStreak());
        long reward = GuildSettings.checkinReward(c.checkinPoints, c.checkinStreakBonus,
                c.checkinMaxStreakBonus, streak);
        plugin.async(() -> {
            try {
                UUID pending = ledger.prepare(attempt);
                if (pending != null) {
                    checkingIn.remove(attempt.player());
                    plugin.sync(() -> plugin.messages().send(player, "checkin-payment-review", "id", pending));
                    return;
                }
            } catch (java.sql.SQLException | RuntimeException e) {
                plugin.getLogger().severe("签到流水创建失败 " + attempt + " " + e);
                checkingIn.remove(attempt.player());
                plugin.sync(() -> plugin.messages().send(player, "funds-failed"));
                return;
            }
            plugin.sync(() -> {
                Runnable proceed = () -> plugin.async(() -> settleCheckin(player, g, m, c, streak, reward, ledger, attempt));
                if (attempt.cost() > 0) debitCheckin(player, ledger, attempt, proceed);
                else proceed.run();
            });
        });
    }

    void debitCheckin(Player player, CheckinLedger ledger, CheckinLedger.Attempt attempt, Runnable proceed) {
        if (player.isOnline()) {
            var stage = plugin.economy().confirmed(player, attempt.cost(), false);
            if (stage != null) {
                stage.whenComplete((paid, error) -> plugin.sync(() ->
                        afterCheckinDebit(player, ledger, attempt, proceed, paid, error)));
                return;
            }
        }
        boolean paid;
        try {
            paid = player.isOnline() && plugin.economy().transferChecked(player, attempt.cost(), false);
        } catch (Exception | LinkageError failure) {
            afterCheckinDebit(player, ledger, attempt, proceed, null, failure);
            return;
        }
        afterCheckinDebit(player, ledger, attempt, proceed, paid, null);
    }

    private void afterCheckinDebit(Player player, CheckinLedger ledger, CheckinLedger.Attempt attempt,
                                   Runnable proceed, Boolean paid, Throwable failure) {
        if (failure == null && Boolean.TRUE.equals(paid)) {
            proceed.run();
            return;
        }
        checkingIn.remove(attempt.player());
        if (failure != null || paid == null) {
            plugin.getLogger().severe("签到扣费结果未知，请核账 " + attempt + " " + failure);
            plugin.messages().send(player, "checkin-payment-review", "id", attempt.id());
        } else {
            finishCheckinPayment(ledger, attempt, "PREPARED", "DECLINED");
            plugin.messages().send(player, "checkin-cost-missing", "cost", plugin.economy().format(attempt.cost()));
        }
    }

    private void settleCheckin(Player player, Guild g, GuildMember m, GuildSettings c, int streak,
                               long reward, CheckinLedger ledger, CheckinLedger.Attempt attempt) {
        CheckinLedger.Result result;
        try {
            result = ledger.settle(attempt, c.checkinGuildCost, reward);
        } catch (java.sql.SQLException | RuntimeException error) {
            plugin.getLogger().severe("签到结算失败 " + attempt + " " + error);
            // 提交响应丢失时可能已经入账。只有原流水仍为 PREPARED 才能发起退款。
            if (attempt.cost() > 0) {
                try {
                    ledger.finish(attempt, "PREPARED", "REFUND_REVIEW");
                } catch (java.sql.SQLException unknown) {
                    checkingIn.remove(attempt.player());
                    plugin.getLogger().severe("签到提交结果未知，请核账 " + attempt + " " + unknown);
                    plugin.sync(() -> plugin.messages().send(player, "checkin-payment-review", "id", attempt.id()));
                    return;
                }
            }
            checkingIn.remove(attempt.player());
            plugin.sync(() -> {
                if (attempt.cost() > 0) creditCheckin(player, ledger, attempt, false, ignored -> {});
                plugin.messages().send(player, "funds-failed");
            });
            return;
        }
        if (result == CheckinLedger.Result.GRANTED && c.checkinGuildCost > 0) pullPoints(g.id(), false);
        plugin.sync(() -> {
            checkingIn.remove(attempt.player());
            if (result == CheckinLedger.Result.GRANTED) {
                java.util.function.Consumer<Boolean> complete = moneyGiven ->
                        completeCheckin(player, g, m, c, attempt.day(), streak, reward, moneyGiven);
                if (attempt.reward() > 0) creditCheckin(player, ledger, attempt, true, complete);
                else complete.accept(false);
                return;
            }
            if (attempt.cost() > 0) creditCheckin(player, ledger, attempt, false, ignored -> {});
            switch (result) {
                case NOT_MEMBER -> plugin.messages().send(player, "not-in-guild");
                case INSUFFICIENT -> plugin.messages().send(player, "checkin-guild-cost-missing",
                        "cost", String.valueOf(c.checkinGuildCost), "guild", g.name());
                default -> plugin.messages().send(player, "checkin-already");
            }
        });
    }

    void creditCheckin(Player player, CheckinLedger ledger, CheckinLedger.Attempt attempt, boolean reward,
                       java.util.function.Consumer<Boolean> complete) {
        double amount = reward ? attempt.reward() : attempt.cost();
        String phase = reward ? "REWARD_REVIEW" : "REFUND_REVIEW";
        java.util.function.Consumer<Boolean> finish = paid -> {
            if (paid) {
                finishCheckinPayment(ledger, attempt, phase, reward ? "DONE" : "REFUNDED");
            } else {
                plugin.getLogger().severe("签到入账未确认，请核账 " + phase + " " + attempt);
                plugin.messages().send(player, "checkin-payment-review", "id", attempt.id());
            }
            complete.accept(paid);
        };
        var stage = plugin.economy().confirmed(player, amount, true);
        if (stage != null) {
            stage.whenComplete((paid, error) -> plugin.sync(() ->
                    finish.accept(error == null && Boolean.TRUE.equals(paid))));
            return;
        }
        boolean paid = false;
        try {
            paid = plugin.economy().transferChecked(player, amount, true);
        } catch (Exception | LinkageError error) {
            plugin.getLogger().severe("签到入账异常 " + attempt.id() + " " + error);
        }
        finish.accept(paid);
    }

    private void finishCheckinPayment(CheckinLedger ledger, CheckinLedger.Attempt attempt, String from, String to) {
        plugin.async(() -> {
            try {
                ledger.finish(attempt, from, to);
            } catch (java.sql.SQLException error) {
                plugin.getLogger().severe("签到结果核销失败，勿重复入账 " + attempt + " " + to + " " + error);
            }
        });
    }

    private void completeCheckin(Player player, Guild g, GuildMember m, GuildSettings c,
                                 long today, int streak, long reward, boolean moneyGiven) {
        m.lastCheckin(today);
        m.checkinStreak(streak);
        saveMemberAsync(m);
        Bukkit.getPluginManager().callEvent(new GuildCheckinEvent(g, player, streak, reward));
        // 分行提示：只列出实际发生的项目，0 / 未配置的不占行
        plugin.messages().sendRaw(player, "checkin-success-header", "streak", streak);
        if (c.checkinCost > 0) {
            plugin.messages().sendRaw(player, "checkin-line-cost",
                    "cost", plugin.economy().format(c.checkinCost));
        }
        if (c.checkinGuildCost > 0) {
            plugin.messages().sendRaw(player, "checkin-line-guild-cost",
                    "guild_cost", String.valueOf(c.checkinGuildCost));
        }
        if (reward > 0) {
            plugin.messages().sendRaw(player, "checkin-line-points", "points", String.valueOf(reward));
        }
        if (moneyGiven) {
            plugin.messages().sendRaw(player, "checkin-line-money",
                    "money", plugin.economy().format(c.checkinMoney));
        }
        plugin.messages().sendRaw(player, "checkin-success-footer");
        if (c.checkinBroadcast && reward > 0) {
            notifyGuild(g.id(), plugin.messages().component("checkin-broadcast",
                    "player", player.getName(), "streak", streak, "points", reward),
                    player.getUniqueId());
        } else if (c.checkinBroadcast) {
            notifyGuild(g.id(), plugin.messages().component("checkin-broadcast-plain",
                    "player", player.getName(), "streak", streak),
                    player.getUniqueId());
        }
        try {
            player.playSound(player.getLocation(), org.bukkit.Sound.ENTITY_PLAYER_LEVELUP, 0.6f, 1.4f);
        } catch (Throwable ignored) {
        }
    }

    /** 管理员强制设置等级（不触发升级事件）。 */
    public void setLevel(Guild g, int level) {
        setLevel(g, level, null);
    }

    /** 设置等级；数据库失败时回滚内存等级，避免界面显示一个从未落库的值。 */
    public void setLevel(Guild g, int level, java.util.function.Consumer<Boolean> done) {
        if (g == null) {
            if (done != null) done.accept(false);
            return;
        }
        int max = conf().maxLevel;
        int target = Math.max(1, Math.min(max, level));
        int old = g.level();
        g.level(target);
        plugin.async(() -> {
            boolean ok;
            try {
                plugin.repo().setLevel(g.id(), target);
                plugin.broadcastGuildChange(g.id());
                ok = true;
            } catch (Exception e) {
                plugin.getLogger().warning("设置工会等级失败: " + e.getMessage());
                ok = false;
            }
            final boolean saved = ok;
            plugin.sync(() -> {
                if (!saved) {
                    Guild cached = guild(g.id());
                    if (cached != null && cached.level() == target) cached.level(old);
                }
                if (done != null) done.accept(saved);
            });
        });
    }

    /** 管理员强制设置点数（不重算等级）。 */
    public void setPoints(Guild g, long points) {
        setPoints(g, points, null);
    }

    /** 设置点数；回调只在主线程执行，用于管理命令在数据库失败时给出明确反馈。 */
    public void setPoints(Guild g, long points, java.util.function.Consumer<Boolean> done) {
        if (g == null) {
            if (done != null) done.accept(false);
            return;
        }
        String id = g.id();
        long value = Math.max(0, points);
        plugin.async(() -> {
            boolean ok;
            try {
                plugin.repo().setPoints(id, value);
                ok = true;
            } catch (Exception e) {
                plugin.getLogger().warning("设置工会点数失败: " + e.getMessage());
                ok = false;
            }
            if (ok) {
                pullPoints(id, false);
            }
            final boolean saved = ok;
            if (done != null) plugin.sync(() -> done.accept(saved));
        });
    }

        /** 纯函数：给定点数时对应的工会等级（不触发事件、不读模型）。 */
    private int levelForPoints(long points) {
        GuildSettings c = conf();
        long cumulative = 0;
        int lvl = 1;
        while (lvl < c.maxLevel && points >= cumulative + c.requiredPoints(lvl)) {
            cumulative += c.requiredPoints(lvl);
            lvl++;
        }
        return lvl;
    }

    // =====================================================================
    // 通知
    // =====================================================================

    /** 只发给本服在线成员（本地即时）。 */
    public void notifyGuild(String guildId, Component text, UUID except) {
        Guild g = guilds.get(guildId);
        if (g == null) {
            return;
        }
        for (UUID u : g.memberMap().keySet()) {
            if (except != null && except.equals(u)) {
                continue;
            }
            Player p = plugin.player(u);
            if (p != null) {
                p.sendMessage(text);
            }
        }
    }

    /** 跨服广播给所有子服的同会成员（本服也会收到，通过 Redis 广播回环，需跳过来源服）。 */
    public void guildBroadcast(String guildId, Component text, UUID except) {
        if (!plugin.bus().isReady()) {
            return; // 单服：notifyGuild 已处理
        }
        String payload = MM.serialize(text);
        final String exceptId = except == null ? "" : except.toString();
        final String server = plugin.serverId();
        // Redis 发布是阻塞 IO，放异步线程，避免主线程卡顿（工会战公告可能很频繁）。
        plugin.async(() -> plugin.bus().publish("GUILD_ANNOUNCE", CrossServerBus.map(
                "guild", guildId, "text", payload, "except", exceptId, "server", server)));
    }

    /**
     * 向工会成员公告：本服即时投递 + 跨服投递（其它子服通过 Redis 收到）。
     * 推荐统一使用此入口，避免重复调用 {@link #notifyGuild} 与 {@link #guildBroadcast}。
     */
    public void announceGuild(String guildId, Component text, UUID except) {
        if (guildId == null || text == null) {
            return;
        }
        notifyGuild(guildId, text, except);
        guildBroadcast(guildId, text, except);
    }

    /** 清理解除过期邀请与冷却记录（心跳调用，防止内存泄漏）。 */
    public void purge() {
        inviteService.purge();
    }

    /** 向本服所有在线玩家广播（用于匹配提示等）。 */
    public void broadcastAll(Component text) {
        Bukkit.getServer().broadcast(text);
    }

    private void notifyMember(UUID uuid, Component text) {
        Player p = plugin.player(uuid);
        if (p != null) {
            p.sendMessage(text);
        }
    }

    /** 收到跨服公告：投递给本服成员（可能在 Redis 线程调用，需切回主线程）。 */
    public void deliverAnnounce(String guildId, String miniText, String except) {
        Component text = Text.mm(miniText);
        UUID skip = null;
        if (except != null && !except.isBlank()) {
            try {
                skip = UUID.fromString(except);
            } catch (IllegalArgumentException ignored) {
            }
        }
        UUID skipFinal = skip;
        plugin.sync(() -> notifyGuild(guildId, text, skipFinal));
    }

    // =====================================================================
    // 在线成员工具
    // =====================================================================

    /** 在线成员数（不分配列表，供 PAPI/GUI 高频调用）。 */
    public int onlineMemberCount(Guild g) {
        if (g == null) {
            return 0;
        }
        int n = 0;
        for (UUID u : g.memberMap().keySet()) {
            if (plugin.player(u) != null) {
                n++;
            }
        }
        return n;
    }

    public List<Player> onlineMembers(Guild g) {
        List<Player> out = new ArrayList<>();
        if (g == null) {
            return out;
        }
        for (UUID u : g.memberMap().keySet()) {
            Player p = plugin.player(u);
            if (p != null) {
                out.add(p);
            }
        }
        return out;
    }
}
