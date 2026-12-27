package com.liu.liuguild.hook;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.api.event.GuildCreateEvent;
import com.liu.liuguild.api.event.GuildDisbandEvent;
import com.liu.liuguild.api.event.GuildJoinEvent;
import com.liu.liuguild.api.event.GuildLeaveEvent;
import com.liu.liuguild.config.MainSettings;
import com.liu.liuguild.model.Guild;
import com.liu.liuguild.module.GuildModule;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitTask;

import java.util.Map;
import java.util.UUID;

/**
 * 用 PlayerTitle 把「工会名」显示成玩家称号。
 *
 * <h3>为什么不需要给每个工会建称号</h3>
 * <p>PlayerTitle 的称号名支持 PlaceholderAPI 变量：聊天前缀与 Tab 前缀显示时都会调用
 * {@code PlaceholderApiUtil.set(player, titleName)}。而 LiuGuild 已经注册了
 * {@code %liuguild_name%}，所以管理员只需要在 PlayerTitle 里创建 <b>一个</b> 称号
 * （文本由 {@code hooks.player-title.guild-title.name} 配置，默认 {@code %liuguild_name_title%}，
 * 显示成「星辰 会长」：工会名 + 手动装备的固定头衔，未装备时自动用职位），成员戴上后显示的就是
 * 各自工会名；工会改名也会在下次渲染时实时生效
 * （无需重建称号，也不受 PlayerTitle 免费版 100 个称号的上限影响）。</p>
 *
 * <h3>同步策略</h3>
 * <ul>
 *   <li>进服 / 入会 / 创建工会：补授并佩戴；</li>
 *   <li>退会 / 被踢 / 解散：回收，回落到 PlayerTitle 的默认称号；</li>
 *   <li>按 {@code recheck-seconds} 对在线玩家定时对账，兜底手动换称号、跨服入退会与漏事件。</li>
 * </ul>
 *
 * <p>PlayerTitle 有展示 / buff / 粒子三个槽位。工会名称号只占「展示槽」，佩戴时不会顶掉
 * 玩家自己的 buff / 粒子称号；{@code force: true}（默认）会替换玩家当前的展示称号
 * （自选 / 战利品称号），想保留可设 {@code force: false}，仅在玩家没有展示称号时佩戴。</p>
 */
public final class GuildNameTitleModule implements GuildModule, Listener {

    private final LiuGuild plugin;
    /** guildId → 本模块最近一次见到的工会名；只用于判断跨服 GUILD_CHANGED 是否真的改了名。 */
    private final Map<String, String> knownNames = new java.util.concurrent.ConcurrentHashMap<>();
    private BukkitTask activationTask;
    private BukkitTask recheckTask;
    private boolean registered;

    public GuildNameTitleModule(LiuGuild plugin) {
        this.plugin = plugin;
    }

    @Override
    public String id() {
        return "guild-name-title";
    }

    @Override
    public int order() {
        // 排在 TitleService（56）之后，保证工会自己的固定头衔先加载完。
        return 57;
    }

    @Override
    public void enable(LiuGuild plugin) {
        // PlayerTitle 的异步初始化可晚于 onEnable，等服务端开始 tick 后再访问其数据库。
        scheduleActivation(2, 100L);
    }

    @Override
    public void reload() {
        if (activationTask == null || !enabled()) {
            apply(0);
        }
    }

    @Override
    public void disable() {
        stop();
    }

    /** 模块是否处于生效状态（供状态命令展示）。 */
    public boolean active() {
        PlayerTitleHook hook = plugin.playerTitle();
        return registered && enabled() && hook != null && hook.guildTitleSupported();
    }

    // =====================================================================
    // 生命周期
    // =====================================================================

    private void scheduleActivation(int retries, long delay) {
        if (activationTask != null) {
            activationTask.cancel();
        }
        activationTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            activationTask = null;
            apply(retries);
        }, delay);
    }

    private void apply(int retries) {
        if (!enabled()) {
            if (plugin.settings().main.playerTitleGuildTitleEnabled) {
                plugin.getLogger().warning("hooks.player-title.guild-title.enabled=true，"
                        + "但 title-id 未配置（0），工会名称号已跳过。");
            }
            stop();
            return;
        }
        PlayerTitleHook hook = plugin.playerTitle();
        if (hook == null || !hook.available()) {
            plugin.getLogger().warning("已开启 hooks.player-title.guild-title，"
                    + "但 PlayerTitle 不可用（未安装 / 初始化失败），工会名称号已跳过。");
            stop();
            return;
        }
        if (!hook.guildTitleSupported()) {
            plugin.getLogger().warning("当前 PlayerTitle 版本缺少工会称号所需的 API"
                    + "（findPlayerTitle / playerUseTitle / removePlayerTitle 等），工会名称号已跳过。");
            stop();
            return;
        }
        if (plugin.papi() == null || !plugin.papi().available()) {
            plugin.getLogger().warning("工会名称号依赖 PlaceholderAPI：缺少 PAPI 时 "
                    + "%liuguild_name% 不会被解析，称号会显示成字面量，已跳过。");
            stop();
            return;
        }
        if (!hook.papiParsing()) {
            plugin.getLogger().warning("PlayerTitle 启动时未检测到 PlaceholderAPI（USE_PAPI=false），"
                    + "称号名里的 %liuguild_name% 不会被解析。请先安装 PAPI 再启动 PlayerTitle/服务器，已跳过。");
            stop();
            return;
        }
        if (!hook.titleExists(titleId())) {
            if (retries > 0) {
                scheduleActivation(retries - 1, 200L);
                return;
            }
            plugin.getLogger().warning("hooks.player-title.guild-title.title-id=" + titleId()
                    + " 查询未成功，工会名称号已跳过。请先检查 PlayerTitle 初始化和数据库，确认称号不存在后再用 "
                    + "/plt title add not &b%liuguild_name_title% 0 0 false 创建称号并回填 ID。");
            stop();
            return;
        }
        plugin.getLogger().info("PlayerTitle 工会称号查询成功，ID=" + titleId());
        syncTitleName(hook);
        if (!registered) {
            Bukkit.getPluginManager().registerEvents(this, plugin);
            registered = true;
        }
        scheduleRecheck();
        // 配置热重载 / 插件重载后，立即校准一次在线玩家（启动时工会数据可能还没加载，sync 会自行跳过）。
        for (Player player : Bukkit.getOnlinePlayers()) {
            sync(player, force());
        }
    }

    /**
     * 把 PlayerTitle 里该称号的名称同步成配置模板（默认「工会名 + 工会」，避免只显示一个名字
     * 看不出是工会）。PlayerTitle 的 updateTitleName 会同步所有玩家已拥有称号的显示名并刷新
     * 在线展示，所以旧玩家不需要重新发放。
     */
    private void syncTitleName(PlayerTitleHook hook) {
        String configured = plugin.settings().main.playerTitleGuildTitleName;
        String name = configured == null || configured.isBlank()
                ? MainSettings.DEFAULT_PLAYER_TITLE_GUILD_TITLE_NAME : configured.strip();
        if (!name.contains("%liuguild_name%") && !name.contains("%liuguild_name_title%")) {
            plugin.getLogger().warning("hooks.player-title.guild-title.name=\"" + configured
                    + "\" 不含 %liuguild_name% 或 %liuguild_name_title%，无法显示各人工会名，已回退默认值: "
                    + MainSettings.DEFAULT_PLAYER_TITLE_GUILD_TITLE_NAME);
            name = MainSettings.DEFAULT_PLAYER_TITLE_GUILD_TITLE_NAME;
        }
        if (!hook.canRenameTitle()) {
            // 旧版 PlayerTitle 不支持读写称号名：保留管理员手动设置的名字。
            return;
        }
        String current = hook.titleName(titleId());
        if (current != null && current.equals(name)) {
            return;
        }
        if (hook.renameTitle(titleId(), name)) {
            plugin.getLogger().info("已将 PlayerTitle 工会称号（ID " + titleId() + "）的名称同步为: " + name);
        } else {
            plugin.getLogger().warning("同步 PlayerTitle 工会称号（ID " + titleId()
                    + "）名称失败，请手动把该称号名改为: " + name);
        }
    }

    private void stop() {
        if (activationTask != null) {
            activationTask.cancel();
            activationTask = null;
        }
        if (recheckTask != null) {
            recheckTask.cancel();
            recheckTask = null;
        }
        if (registered) {
            HandlerList.unregisterAll(this);
            registered = false;
        }
    }

    private void scheduleRecheck() {
        if (recheckTask != null) {
            recheckTask.cancel();
            recheckTask = null;
        }
        int seconds = plugin.settings().main.playerTitleGuildTitleRecheckSeconds;
        if (seconds <= 0) {
            return;
        }
        long ticks = seconds * 20L;
        // 主线程执行：PlayerTitle API 内部会同步写库并触发 Bukkit 事件，不能放到异步线程。
        recheckTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            PlayerTitleHook hook = plugin.playerTitle();
            if (hook != null && !hook.titleExists(titleId())) {
                plugin.getLogger().warning("PlayerTitle 中的工会名称号（ID " + titleId()
                        + "）已不存在，停止工会称号对账。");
                stop();
                return;
            }
            for (Player player : Bukkit.getOnlinePlayers()) {
                sync(player, force());
            }
        }, ticks, ticks);
    }

    // =====================================================================
    // 事件
    // =====================================================================

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        // PlayerTitle 的 loginDelay 默认 1 秒，延迟 2 秒等它把玩家称号缓存建好。
        plugin.syncDelayed(() -> {
            if (registered) {
                sync(player, force());
            }
        }, 40L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGuildCreate(GuildCreateEvent event) {
        if (event.creator() != null) {
            sync(event.creator(), force());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGuildJoin(GuildJoinEvent event) {
        if (event.player() != null) {
            sync(event.player(), force());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGuildLeave(GuildLeaveEvent event) {
        if (event.player() != null) {
            clear(event.player().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGuildDisband(GuildDisbandEvent event) {
        Guild guild = event.guild();
        if (guild == null) {
            return;
        }
        knownNames.remove(guild.id());
        // 解散不会再给每个成员单独发 GuildLeaveEvent，这里按成员列表统一回收。
        for (UUID uuid : guild.memberMap().keySet()) {
            clear(uuid);
        }
    }

    /**
     * 工会改名后刷新在线成员的展示（聊天每次渲染都会重新解析 PAPI，
     * 但 Tab 前缀由 PlayerScoreboard 缓存，需要主动 refresh 才会变）。
     */
    public void onGuildRenamed(Guild guild) {
        if (!active() || guild == null) {
            return;
        }
        knownNames.put(guild.id(), guild.name());
        for (UUID uuid : guild.memberMap().keySet()) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null) {
                continue;
            }
            PlayerTitleHook hook = plugin.playerTitle();
            if (hook != null && hook.available()) {
                hook.refresh(uuid);
            }
            sync(player, force());
        }
    }

    @Override
    public void onCrossServer(String type, Map<String, String> data) {
        if (!registered || !"GUILD_CHANGED".equals(type)) {
            return;
        }
        String guildId = data.get("guild");
        if (guildId == null || guildId.isBlank()) {
            return;
        }
        String from = data.get("server");
        if (from != null && from.equals(plugin.serverId())) {
            return; // 本服改名时 GuildManager 已经同步刷新过，避免重复刷新
        }
        // GUILD_CHANGED 覆盖所有工会变更（入会/银行/商店/buff…），只有真改名才需要刷新
        // 在线成员的 Tab 前缀，否则会给活跃工会造成大量无意义的 PlayerTitle 重读。
        // GuildSyncModule（order 50）收到消息后是异步重载工会的，所以延迟两次检查：
        // 第一次通常已拿到新名字；重载慢时第二次兜底。
        plugin.syncDelayed(() -> refreshIfRenamed(guildId), 100L);
        plugin.syncDelayed(() -> refreshIfRenamed(guildId), 400L);
    }

    /**
     * 工会固定头衔换装 / 卸下后调用：聊天前缀每条消息都会重新解析 PAPI，但 Tab 前缀
     * 由 PlayerScoreboard 缓存，需要让 PlayerTitle 重新读取并刷新该玩家。
     */
    public void onFixedTitleChanged(UUID player) {
        if (!active() || player == null) {
            return;
        }
        PlayerTitleHook hook = plugin.playerTitle();
        if (hook != null && hook.available()) {
            hook.refresh(player);
        }
    }

    /** 工会名变化时才刷新该会在线成员，避免被高频 GUILD_CHANGED 触发无意义刷新。 */
    private void refreshIfRenamed(String guildId) {
        if (!registered) {
            return;
        }
        Guild guild = plugin.guilds().guild(guildId);
        if (guild == null) {
            return;
        }
        String previous = knownNames.put(guild.id(), guild.name());
        if (previous != null && previous.equals(guild.name())) {
            return;
        }
        onGuildRenamed(guild);
    }

    // =====================================================================
    // 同步
    // =====================================================================

    private void sync(Player player, boolean force) {
        sync(player, force, 0);
    }

    /**
     * @param retry 工会数据尚未载入时的重试次数。启动初期 {@code guildOf} 会短暂返回 null，
     *              此时既不能授予也不能回收，延后重试而不是把称号误删。
     */
    private void sync(Player player, boolean force, int retry) {
        if (player == null || !player.isOnline()) {
            return;
        }
        PlayerTitleHook hook = plugin.playerTitle();
        int titleId = titleId();
        if (hook == null || !hook.guildTitleSupported() || titleId <= 0) {
            return;
        }
        UUID uuid = player.getUniqueId();
        Guild guild = plugin.guilds().guildOf(uuid);
        if (guild == null) {
            if (!plugin.guilds().loaded()) {
                // 全量载入通常几秒内结束，最多重试 6 次（约 30 秒）。
                if (retry < 6) {
                    plugin.syncDelayed(() -> {
                        if (registered) {
                            sync(player, force, retry + 1);
                        }
                    }, 100L);
                }
                return;
            }
            clear(uuid);
            return;
        }
        if (hook.showing(uuid, titleId)) {
            return;
        }
        if (!force && hook.showingAny(uuid)) {
            return;
        }
        hook.grantAndEquip(uuid, titleId);
    }

    private void clear(UUID uuid) {
        PlayerTitleHook hook = plugin.playerTitle();
        int titleId = titleId();
        if (hook == null || !hook.guildTitleSupported() || titleId <= 0 || uuid == null) {
            return;
        }
        if (hook.owns(uuid, titleId)) {
            hook.revoke(uuid, titleId);
        }
    }

    private boolean enabled() {
        MainSettings main = plugin.settings().main;
        return main.playerTitleGuildTitleEnabled && main.playerTitleGuildTitleId > 0;
    }

    private int titleId() {
        return plugin.settings().main.playerTitleGuildTitleId;
    }

    private boolean force() {
        return plugin.settings().main.playerTitleGuildTitleForce;
    }
}
