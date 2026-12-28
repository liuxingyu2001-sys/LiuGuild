package com.liu.liuguild.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** 签到金币支持小数。外部操作前先保存意图，遇到中断时只允许人工核对。 */
public final class CheckinLedger {
    public record Attempt(UUID id, String server, UUID player, String guild, long day, double cost, double reward) {
        public Attempt {
            if (!Double.isFinite(cost) || !Double.isFinite(reward) || cost < 0 || reward < 0)
                throw new IllegalArgumentException("签到金额无效");
        }
        public boolean paid() { return cost > 0 || reward > 0; }
    }
    public enum Result { GRANTED, ALREADY, INSUFFICIENT, NOT_MEMBER }

    private final Database db;
    private final String table;

    public CheckinLedger(Database db) {
        this.db = db;
        this.table = "`" + db.t("checkin_payments") + "`";
    }

    /** 同一玩家同一天有未决流水时返回原编号，调用方不得再次扣款。 */
    public UUID prepare(Attempt a) throws SQLException {
        if (!a.paid()) return null;
        try (var c = db.source().getConnection()) {
            c.setAutoCommit(false);
            try {
                // 首条写入先取得 SQLite 写锁或 InnoDB 的会员行锁，串行化跨服申请。
                try (var lock = c.prepareStatement("UPDATE `" + db.t("guild_members")
                        + "` SET player_uuid=player_uuid WHERE player_uuid=?")) {
                    lock.setString(1, a.player().toString());
                    lock.executeUpdate();
                }
                UUID pending = null;
                try (var ps = c.prepareStatement("SELECT op_id FROM " + table
                        + " WHERE player_uuid=? AND checkin_day=?"
                        + " AND phase IN ('PREPARED','REFUND_REVIEW','REWARD_REVIEW')"
                        + " ORDER BY updated_at,op_id LIMIT 1")) {
                    ps.setString(1, a.player().toString());
                    ps.setLong(2, a.day());
                    try (var rows = ps.executeQuery()) {
                        if (rows.next()) pending = UUID.fromString(rows.getString(1));
                    }
                }
                if (pending == null) insert(c, a);
                c.commit();
                return pending;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private void insert(Connection c, Attempt a) throws SQLException {
        try (var ps = c.prepareStatement("INSERT INTO " + table
                     + " (op_id,server_id,player_uuid,guild_id,checkin_day,cost,reward,phase,updated_at)"
                     + " VALUES (?,?,?,?,?,?,?,'PREPARED',?)")) {
            ps.setString(1, a.id().toString());
            ps.setString(2, a.server());
            ps.setString(3, a.player().toString());
            ps.setString(4, a.guild());
            ps.setLong(5, a.day());
            ps.setDouble(6, a.cost());
            ps.setDouble(7, a.reward());
            ps.setLong(8, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    public void finish(Attempt a, String previous, String phase) throws SQLException {
        try (var c = db.source().getConnection()) {
            move(c, a, previous, phase);
        }
    }

    private void move(Connection c, Attempt a, String previous, String phase) throws SQLException {
        try (var ps = c.prepareStatement("UPDATE " + table
                + " SET phase=?,updated_at=? WHERE op_id=? AND phase=?")) {
            ps.setString(1, phase);
            ps.setLong(2, System.currentTimeMillis());
            ps.setString(3, a.id().toString());
            ps.setString(4, previous);
            if (ps.executeUpdate() != 1) throw new SQLException("签到流水状态不匹配 " + a.id());
        }
    }

    /** 扣工会点数、领取个人资金与登记下一步外部操作共用事务，重复签到回滚所有点数改动。 */
    public Result settle(Attempt a, long guildCost, long points) throws SQLException {
        if (guildCost < 0 || points < 0) throw new IllegalArgumentException("签到点数无效");
        try (var c = db.source().getConnection()) {
            c.setAutoCommit(false);
            try {
                if (a.paid()) move(c, a, "PREPARED", "SETTLING");
                var before = c.setSavepoint();
                Result result = grant(c, a, guildCost, points);
                if (result != Result.GRANTED) c.rollback(before);
                if (a.paid()) {
                    String phase = result == Result.GRANTED
                            ? (a.reward() > 0 ? "REWARD_REVIEW" : "DONE")
                            : (a.cost() > 0 ? "REFUND_REVIEW" : "DECLINED");
                    move(c, a, "SETTLING", phase);
                }
                c.commit();
                return result;
            } catch (SQLException | RuntimeException ex) {
                c.rollback();
                throw ex;
            }
        }
    }

    private Result grant(Connection c, Attempt a, long guildCost, long points) throws SQLException {
        try (var ps = c.prepareStatement("SELECT 1 FROM `" + db.t("guild_members")
                + "` WHERE player_uuid=? AND guild_id=?" + (db.isSqlite() ? "" : " FOR UPDATE"))) {
            ps.setString(1, a.player().toString());
            ps.setString(2, a.guild());
            try (var rows = ps.executeQuery()) {
                if (!rows.next()) return Result.NOT_MEMBER;
            }
        }
        if (guildCost > 0) {
            try (var ps = c.prepareStatement("UPDATE `" + db.t("guilds")
                    + "` SET points=points-? WHERE guild_id=? AND points>=?")) {
                ps.setLong(1, guildCost);
                ps.setString(2, a.guild());
                ps.setLong(3, guildCost);
                if (ps.executeUpdate() != 1) return Result.INSUFFICIENT;
            }
        }
        return new PersonalFundsRepository(db).grantCheckin(c, a.player(), a.day(), points)
                ? Result.GRANTED : Result.ALREADY;
    }
}
