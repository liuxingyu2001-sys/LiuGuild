package com.liu.liuguild.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 只有明确未调用外部接口的状态可以自动接管。所有状态转换都以旧状态为条件。 */
public final class PaymentLedger {
    public record Order(String id, String server, UUID player, String guild, String action,
                        String currency, long amount, long bankDelta) { }
    public record Pending(Order order, String phase) { }
    @FunctionalInterface
    public interface Mutation { boolean apply(Connection c) throws SQLException; }

    private final Database db;
    private final String table;

    public PaymentLedger(Database db) {
        this.db = db;
        table = "`" + db.t("guild_payments") + "`";
    }

    /** 存入/购买先记扣款意图。取款先在同一事务扣银行并创建待发放流水。 */
    public boolean begin(Order o) throws SQLException {
        boolean payout = o.bankDelta() < 0;
        try (var c = db.source().getConnection()) {
            c.setAutoCommit(false);
            try (var ps = c.prepareStatement("INSERT INTO " + table
                    + " (op_id,server_id,player_uuid,guild_id,action_type,currency,amount,bank_delta,phase,created_at,updated_at)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                ps.setString(1, o.id());
                ps.setString(2, o.server());
                ps.setString(3, o.player().toString());
                ps.setString(4, o.guild());
                ps.setString(5, o.action());
                ps.setString(6, o.currency());
                ps.setLong(7, o.amount());
                ps.setLong(8, o.bankDelta());
                ps.setString(9, payout ? "PAYOUT_DUE" : "CHARGING");
                ps.setLong(10, System.currentTimeMillis());
                ps.setLong(11, System.currentTimeMillis());
                ps.executeUpdate();
                // 玩家可能在主线程校验和异步扣款之间退会。与扣款处于同一事务。
                if (payout && (!new GuildRepository(db).addBank(c, o.guild(), o.bankDelta())
                        || !isMember(c, o))) {
                    c.rollback();
                    return false;
                }
                c.commit();
                return true;
            } catch (Exception e) { c.rollback(); throw e; }
        }
    }

    private boolean isMember(Connection c, Order o) throws SQLException {
        try (var ps = c.prepareStatement("SELECT 1 FROM `" + db.t("guild_members")
                + "` WHERE guild_id=? AND player_uuid=?" + (db.isSqlite() ? "" : " FOR UPDATE"))) {
            ps.setString(1, o.guild());
            ps.setString(2, o.player().toString());
            try (var row = ps.executeQuery()) { return row.next(); }
        }
    }

    public boolean move(Order o, String from, String to) throws SQLException {
        return move(o, from, to, c -> true);
    }

    /** 先锁流水再修改权益；失败和异常均回滚，提交结果未知时由下一次条件更新判定。 */
    public boolean move(Order o, String from, String to, Mutation mutation) throws SQLException {
        try (var c = db.source().getConnection()) {
            c.setAutoCommit(false);
            try (var ps = c.prepareStatement("UPDATE " + table
                    + " SET phase=?,updated_at=? WHERE op_id=? AND server_id=? AND phase=?")) {
                ps.setString(1, to);
                ps.setLong(2, System.currentTimeMillis());
                ps.setString(3, o.id());
                ps.setString(4, o.server());
                ps.setString(5, from);
                if (ps.executeUpdate() != 1 || !mutation.apply(c)) {
                    c.rollback();
                    return false;
                }
                c.commit();
                return true;
            } catch (Exception e) { c.rollback(); throw e; }
        }
    }

    public List<Pending> pending(String server, long cutoff, boolean includeUncertain) throws SQLException {
        List<Pending> rows = new ArrayList<>();
        String phases = includeUncertain ? "phase NOT IN ('DONE','REVERSED','DECLINED')"
                : "phase IN ('CHARGED','REFUND_DUE','PAYOUT_DUE','REVERSE_DUE')";
        try (var c = db.source().getConnection();
             var ps = c.prepareStatement("SELECT * FROM " + table + " WHERE server_id=? AND updated_at<=? AND " + phases)) {
            ps.setString(1, server);
            ps.setLong(2, cutoff);
            try (var r = ps.executeQuery()) {
                while (r.next()) {
                    Order o = new Order(r.getString("op_id"), server, UUID.fromString(r.getString("player_uuid")),
                            r.getString("guild_id"), r.getString("action_type"), r.getString("currency"),
                            r.getLong("amount"), r.getLong("bank_delta"));
                    rows.add(new Pending(o, r.getString("phase")));
                }
            }
        }
        return rows;
    }
}
