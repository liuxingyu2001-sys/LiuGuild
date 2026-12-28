package com.liurally.api;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import java.util.UUID;

/** 主线程桥接。仅使用 JDK 参数，子服不跨插件共享类加载器。 */
public final class RallyLink {
    public record Ticket(UUID player, UUID token, boolean launch) {}
    private final String activity;
    private Plugin node;
    private boolean installed;

    public RallyLink(String activity) { this.activity = activity; }

    public boolean enabled() {
        if (node == null || !node.isEnabled()) node = Bukkit.getPluginManager().getPlugin("LiuRally");
        if (node != null) installed = true;
        return installed;
    }

    private Object invoke(String method, Class<?>[] signature, Object... args) {
        try {
            if (node == null || !node.isEnabled()) return null;
            return node.getClass().getMethod(method,signature).invoke(node,args);
        } catch (ReflectiveOperationException | LinkageError error) { return null; }
    }

    public int claim(UUID id, String token, boolean go) {
        if (!enabled()) return 1;
        Object result = invoke("claim",new Class<?>[]{String.class,UUID.class,String.class,boolean.class},
                activity,id,token,go);
        return result instanceof Integer code ? code : -2;
    }

    public void cancel(UUID id,String token) {
        if (enabled()) invoke("cancel",new Class<?>[]{String.class,UUID.class,String.class},activity,id,token);
    }

    public boolean blocked(UUID id) {
        return enabled() && !Boolean.FALSE.equals(invoke("blocked",new Class<?>[]{String.class,UUID.class},activity,id));
    }

    public boolean returnAfterRestore(UUID id, String token, String target) {
        return enabled() && Boolean.TRUE.equals(invoke("returnAfterRestore",
                new Class<?>[]{String.class,UUID.class,String.class,String.class},activity,id,token,target));
    }

    public String location(UUID id) {
        if (!enabled()) return null;
        Object result = invoke("location",new Class<?>[]{UUID.class},id);
        return result instanceof String server ? server : null;
    }
}
