package com.liu.liuguild.hook;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Vault 经济钩子（软依赖）。
 *
 * <p>这里刻意用反射而不是直接引用 {@code net.milkbowl.vault.economy.Economy}：
 * Vault 只是 {@code softdepend}，未安装时插件类加载器里根本没有 Vault API。
 * 如果本类带直接类型引用，主类即使只想构造一个“无经济”的降级实例也会触发
 * {@link NoClassDefFoundError}。反射让本类在任何环境下都能安全加载，所有方法在
 * 无 Vault 时按“无经济”语义降级：检查放行、扣款成功、存款失败、余额 0。</p>
 */
public final class EconomyHook {

    private static final String ECONOMY_CLASS = "net.milkbowl.vault.economy.Economy";

    private Object economy;
    private Class<?> serviceType;

    /** Never move an existing order between economies, including late refunds. */
    private boolean currentProvider() {
        if (economy == null || serviceType == null) return false;
        try {
            var service = Bukkit.getServicesManager().getRegistration(serviceType);
            return service != null && service.getProvider() == economy && service.getPlugin().isEnabled();
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private Method hasMethod;
    private Method withdrawMethod;
    private Method depositMethod;
    private Method formatMethod;
    private Method balanceMethod;
    private Method transactionSuccessMethod;

    private final Plugin owner;

    public EconomyHook() {
        this(null);
    }

    public EconomyHook(Plugin owner) {
        this.owner = owner;
        try {
            Plugin vault = Bukkit.getPluginManager().getPlugin("Vault");
            if (vault == null || !vault.isEnabled()) {
                return;
            }
            ClassLoader loader = vault.getClass().getClassLoader();
            Class<?> api = Class.forName(ECONOMY_CLASS, false, loader);
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object registration = Bukkit.getServicesManager().getRegistration((Class) api);
            if (registration == null) {
                return;
            }
            Object provider = registration.getClass().getMethod("getProvider").invoke(registration);
            if (provider == null || !api.isInstance(provider)) {
                return;
            }
            Method has = api.getMethod("has", OfflinePlayer.class, double.class);
            Method withdraw = api.getMethod("withdrawPlayer", OfflinePlayer.class, double.class);
            Method deposit = api.getMethod("depositPlayer", OfflinePlayer.class, double.class);
            Method format = api.getMethod("format", double.class);
            Method balance = api.getMethod("getBalance", OfflinePlayer.class);
            Class<?> response = Class.forName(
                    "net.milkbowl.vault.economy.EconomyResponse", false, loader);
            Method success = response.getMethod("transactionSuccess");
            this.serviceType = api;
            this.economy = provider;
            this.hasMethod = has;
            this.withdrawMethod = withdraw;
            this.depositMethod = deposit;
            this.formatMethod = format;
            this.balanceMethod = balance;
            this.transactionSuccessMethod = success;
        } catch (Throwable ignored) {
            // Vault 未安装、API 版本不兼容或经济服务尚未注册：保持无经济降级。
            this.economy = null;
        }
    }

    // The configured cost must not silently become zero when a previously bound wallet disappears.
    public boolean available() {
        return economy != null;
    }

    public boolean has(OfflinePlayer player, double amount) {
        if (economy != null && !currentProvider()) return false;
        if (economy == null || player == null) {
            return true; // 无经济插件时不阻拦
        }
        try {
            return Boolean.TRUE.equals(hasMethod.invoke(economy, player, amount));
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean withdraw(OfflinePlayer player, double amount) {
        if (economy != null && !currentProvider()) return false;
        if (economy == null || player == null) {
            return true;
        }
        try {
            return transferChecked(player, amount, false);
        } catch (Throwable t) {
            if (owner != null) owner.getLogger().severe("工会金币交易结果不明，请核账 玩家=" + player.getUniqueId()
                    + " 金额=" + amount + " 入账=false " + t);
            return false;
        }
    }

    public boolean deposit(OfflinePlayer player, double amount) {
        if (!currentProvider() || player == null) {
            return false;
        }
        try {
            return transferChecked(player, amount, true);
        } catch (Throwable t) {
            if (owner != null) owner.getLogger().severe("工会金币交易结果不明，请核账 玩家=" + player.getUniqueId()
                    + " 金额=" + amount + " 入账=true " + t);
            return false;
        }
    }

    /**
     * A null stage selects the original Vault path only before any submission. A failed stage
     * means an unknown outcome. Never interpret that as a decline or retry the transfer.
     */
    public CompletionStage<Boolean> confirmed(OfflinePlayer player, double amount, boolean credit) {
        if (economy == null) return null;
        if (!currentProvider()) return CompletableFuture.completedFuture(false);
        try {
            Method probe;
            try {
                probe = economy.getClass().getMethod("supportsConfirmedTransfers");
            } catch (NoSuchMethodException legacy) {
                return null;
            }
            Object supported = probe.invoke(economy);
            if (Boolean.FALSE.equals(supported)) return null;
            if (!Boolean.TRUE.equals(supported) || player == null || !Double.isFinite(amount) || amount <= 0) {
                return CompletableFuture.completedFuture(false);
            }
            Method transfer = economy.getClass().getMethod("transferConfirmedAsync", UUID.class, double.class, boolean.class);
            Object submitted = transfer.invoke(economy, player.getUniqueId(), amount, credit);
            if (!(submitted instanceof CompletionStage<?> stage)) {
                return CompletableFuture.failedFuture(new IllegalStateException("未返回异步支付结果"));
            }
            Method success = transactionSuccessMethod;
            var receipt = stage.thenApply(response -> {
                if (response == null) throw new IllegalStateException("未返回支付结果");
                try {
                    return checkedReceipt(response, amount, success);
                } catch (ReflectiveOperationException invalid) {
                    throw new IllegalStateException("无法识别支付结果", invalid);
                }
            });
            if (owner == null) return receipt;
            var log = owner.getLogger();
            UUID id = player.getUniqueId();
            return receipt.whenComplete((paid, error) -> {
                if (!owner.isEnabled()) {
                    log.severe("停用后收到工会金币回执，请核账 玩家=" + id + " 金额=" + amount
                            + " 入账=" + credit + " 成功=" + paid + " 异常=" + error);
                }
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    /** 流水交易不能把调用异常误当作明确拒绝。 */
    public boolean transferChecked(OfflinePlayer player, long amount, boolean credit)
            throws ReflectiveOperationException {
        return transferChecked(player, (double) amount, credit);
    }

    public boolean transferChecked(OfflinePlayer player, double amount, boolean credit)
            throws ReflectiveOperationException {
        if (!currentProvider() || player == null || !Double.isFinite(amount) || amount <= 0) return false;
        Object response = (credit ? depositMethod : withdrawMethod).invoke(economy, player, amount);
        if (response == null) throw new IllegalStateException("Vault 未返回交易结果");
        return checkedReceipt(response, amount, transactionSuccessMethod);
    }

    private static boolean checkedReceipt(Object response, double amount, Method success)
            throws ReflectiveOperationException {
        boolean paid = (boolean) success.invoke(response);
        if (paid && Double.compare(amount, response.getClass().getField("amount").getDouble(response)) != 0)
            throw new IllegalStateException("确认金额与订单不符");
        if (!paid && !"FAILURE".equals(String.valueOf(response.getClass().getField("type").get(response))))
            throw new IllegalStateException("付款结果未明确拒绝");
        return paid;
    }

    public String format(double amount) {
        if (!currentProvider()) {
            return String.format("%.0f", amount);
        }
        try {
            return String.valueOf(formatMethod.invoke(economy, amount));
        } catch (Throwable t) {
            return String.format("%.0f", amount);
        }
    }

    /** 玩家当前余额；无经济插件或查询失败返回 0。 */
    public double balance(OfflinePlayer player) {
        if (!currentProvider() || player == null) {
            return 0;
        }
        try {
            Object value = balanceMethod.invoke(economy, player);
            return value instanceof Number n ? n.doubleValue() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }
}
