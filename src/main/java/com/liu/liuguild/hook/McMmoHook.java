package com.liu.liuguild.hook;

import com.liu.liuguild.LiuGuild;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.PermissionAttachment;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** mcMMO 2.3：事件拦截配合临时权限，避免被动精通直接通过权限判定。 */
public final class McMmoHook implements Listener {

    private final LiuGuild plugin;
    private boolean available;
    private final Set<String> nodes = new LinkedHashSet<>();
    private final Map<UUID, PermissionAttachment> masks = new HashMap<>();
    private final Set<UUID> awaitingUser = new HashSet<>();
    private Method getUser;
    private Method reset;
    private boolean warned;
    private Class<? extends Event> abilityEvent;
    private Class<? extends Event> notificationEvent;

    public McMmoHook(LiuGuild plugin) {
        this.plugin = plugin;
    }

    /** 初始化并登记事件；mcMMO 缺失或功能关闭时静默跳过。 */
    public void register() {
        Plugin dependency = Bukkit.getPluginManager().getPlugin("mcMMO");
        if (dependency == null || !dependency.isEnabled()) {
            return;
        }
        abilityEvent = eventClass(dependency,
                "com.gmail.nossr50.events.skills.abilities.McMMOPlayerAbilityActivateEvent");
        notificationEvent = eventClass(dependency,
                "com.gmail.nossr50.events.skills.McMMOPlayerNotificationEvent");
        if (abilityEvent == null && notificationEvent == null) {
            plugin.getLogger().warning("检测到 mcMMO，但未找到预期的技能事件；mcMMO 屏蔽未启用。");
            return;
        }
        available = true;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (String name : List.of("skills.secondaryabilities.SubSkillEvent",
                "skills.unarmed.McMMOPlayerDisarmEvent", "experience.McMMOPlayerPreXpGainEvent",
                "experience.McMMOPlayerXpGainEvent", "skills.rupture.McMMOEntityDamageByRuptureEvent")) {
            var type = eventClass(dependency, "com.gmail.nossr50.events." + name);
            if (type != null) registerEvent(type, this::suppressAbility);
            else plugin.getLogger().warning("mcMMO 缺少事件 " + name);
        }
        try {
            var loader = dependency.getClass().getClassLoader();
            var skills = Class.forName("com.gmail.nossr50.datatypes.skills.SubSkillType", false, loader);
            var node = skills.getMethod("getPermissionNodeAddress");
            for (Object skill : skills.getEnumConstants()) {
                String key = (String) node.invoke(skill);
                if (key != null && key.startsWith("mcmmo.")) nodes.add(key);
            }
            getUser = Class.forName("com.gmail.nossr50.util.player.UserManager", false, loader)
                    .getMethod("getPlayer", Player.class);
            reset = getUser.getReturnType().getMethod("resetAbilityMode");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            plugin.getLogger().warning("mcMMO 被动权限或能力重置接口不完整: " + e);
        }
        if (abilityEvent != null) {
            registerEvent(abilityEvent, this::suppressAbility);
        }
        if (notificationEvent != null) {
            registerEvent(notificationEvent, this::suppressNotification);
        }
        plugin.getLogger().info("mcMMO 兼容已注册：工会战期间按 hooks.mcmmo.block-in-war 屏蔽技能、经验与提示，子技能节点=" + nodes.size());
    }

    public boolean available() {
        return available;
    }

    private void registerEvent(Class<? extends Event> type, java.util.function.Consumer<Event> handler) {
        Bukkit.getPluginManager().registerEvent(type, this, EventPriority.HIGHEST,
                (listener, event) -> { if (type.isInstance(event)) handler.accept(event); }, plugin, true);
    }

    private void suppressAbility(Event event) {
        if (!(event instanceof Cancellable cancel)) return;
        Player player = playerOf(event);
        if (player != null && inWar(player)) cancel.setCancelled(true);
        if (event instanceof org.bukkit.event.entity.EntityEvent damage) {
            if (damage.getEntity() instanceof Player target && inWar(target)) cancel.setCancelled(true);
            try {
                Object attacker = event.getClass().getMethod("getMcMMODamager").invoke(event);
                if (attacker != null && attacker.getClass().getMethod("getPlayer").invoke(attacker)
                        instanceof Player source && inWar(source)) cancel.setCancelled(true);
            } catch (ReflectiveOperationException ignored) { }
        }
    }

    private void suppressNotification(Event event) {
        suppressAbility(event);
    }

    public void enforce(Player player) {
        if (!available || !player.isOnline()) return;
        UUID id = player.getUniqueId();
        if (!inWar(player)) {
            release(id);
            return;
        }
        if (masks.containsKey(id) && !awaitingUser.contains(id)) return;
        try {
            if (!masks.containsKey(id)) {
                var attachment = player.addAttachment(plugin);
                masks.put(id, attachment);
                for (String key : nodes) attachment.setPermission(key, false);
                if (!warned && nodes.stream().anyMatch(player::hasPermission)) {
                    warned = true;
                    plugin.getLogger().warning("权限插件未覆盖全部 mcMMO 子技能权限，请核对战中权限");
                }
            }
            if (reset != null) {
                Object user = getUser.invoke(null, player);
                if (user == null) awaitingUser.add(id);
                else {
                    awaitingUser.remove(id);
                    reset.invoke(user);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().warning("mcMMO 战中屏蔽不完整: " + e);
        }
    }

    public void tick() {
        if (!available || (masks.isEmpty() && !plugin.settings().main.mcmmoBlockInWar)) return;
        for (Player p : Bukkit.getOnlinePlayers()) enforce(p);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) { release(event.getPlayer().getUniqueId()); }

    private void release(UUID id) {
        awaitingUser.remove(id);
        var mask = masks.remove(id);
        if (mask != null) {
            try { mask.remove(); }
            catch (RuntimeException e) { plugin.getLogger().warning("清除 mcMMO 临时权限失败 " + id + ": " + e); }
        }
    }

    public void close() {
        available = false;
        for (UUID id : List.copyOf(masks.keySet())) release(id);
    }

    private boolean inWar(Player player) {
        return plugin.settings().main.mcmmoBlockInWar
                && plugin.war() != null
                && plugin.war().isWarRestricted(player.getUniqueId());
    }

    private Player playerOf(Event event) {
        try {
            Method getPlayer = event.getClass().getMethod("getPlayer");
            Object value = getPlayer.invoke(event);
            return value instanceof Player p ? p : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Class<? extends Event> eventClass(Plugin dependency, String name) {
        try {
            Class<?> type = Class.forName(name, false, dependency.getClass().getClassLoader());
            if (Event.class.isAssignableFrom(type)) {
                return (Class<? extends Event>) type;
            }
        } catch (ClassNotFoundException | LinkageError ignored) {
        }
        return null;
    }
}
