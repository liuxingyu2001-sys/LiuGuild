package com.liu.liuguild.hook;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** 主线程调用。只读对方的本地状态，不能在状态查询中反查对方。 */
public final class BattleGate {
    private final Plugin owner;
    private final Map<UUID, Reservation> transfers = new HashMap<>();
    // 按实现类缓存，重载后使用新类的接口，不持有对方的插件实例。
    private static final ClassValue<Optional<Method>> STATUS = new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
            try {
                return Optional.of(type.getMethod("battleStatus", UUID.class));
            } catch (NoSuchMethodException missing) {
                return Optional.empty();
            }
        }
    };
    private boolean warned;

    public BattleGate(Plugin owner) {
        this.owner = owner;
    }

    public String peer(UUID id) {
        Plugin other = Bukkit.getPluginManager().getPlugin("CombatDraft");
        if (other == null || !other.isEnabled()) return "FREE";
        try {
            return query(other, id);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            if (!warned) {
                owner.getLogger().warning("无法确认 " + other.getName() + " 战斗状态，请同步升级两个插件。已暂停冲突操作：" + error);
                warned = true;
            }
            return "UNKNOWN";
        }
    }

    static String query(Object other, UUID id) throws ReflectiveOperationException {
        Method method = STATUS.get(other.getClass()).orElseThrow(NoSuchMethodException::new);
        Object state = method.invoke(other, id);
        if ("FREE".equals(state) || "BUSY".equals(state) || "CHECKING".equals(state)) return (String) state;
        return "UNKNOWN";
    }

    public boolean busy(UUID id) {
        return transfers.containsKey(id);
    }

    // 代理没有成功回执。离线立即释放，切服失败超时兜底；旧任务不能解除新传送。
    public Reservation reserve(UUID id) {
        Reservation token = new Reservation(id);
        Bukkit.getScheduler().runTaskLater(owner, token, 600L);
        transfers.put(id, token);
        return token;
    }

    public final class Reservation implements Runnable {
        private final UUID id;

        private Reservation(UUID id) {
            this.id = id;
        }

        /** 只有当前请求可继续发送，超时、已离线或被新请求替换的回调都作废。 */
        public boolean claim() {
            return transfers.remove(id, this);
        }

        @Override
        public void run() {
            claim();
        }
    }

    /** 发代理消息前先占用，发送异常时同步回滚。 */
    public boolean dispatch(UUID id, Runnable send) {
        if (busy(id) || !"FREE".equals(peer(id))) return false;
        Reservation token = reserve(id);
        try {
            send.run();
            return true;
        } catch (RuntimeException | Error failure) {
            token.run();
            throw failure;
        }
    }

    public void clear(UUID id) {
        transfers.remove(id);
    }
}
