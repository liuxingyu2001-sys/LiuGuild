package com.liu.liuguild.war;

import com.liu.liuguild.db.Database;
import com.liu.liuguild.db.GuildRepository;
import java.sql.*;
import java.util.*;

/** 赛季数据库协议：数据库是真源；代理仅负责切服，轮询负责到达、返程与失联检测。 */
public final class SeasonRepository {
    public record Event(String id, String mode, String host, String state, long until, long heartbeat) {}
    public record Entry(String event, UUID player, String guild, String source, String world,
                        double x, double y, double z, float yaw, float pitch, String state) {}
    private static final long RETURN_GRACE_MS = java.time.Duration.ofDays(1).toMillis();
    private final Database db;
    public SeasonRepository(Database db) { this.db = db; }
    private String t(String table) { return "`" + db.t("season_" + table) + "`"; }
    public void init() throws SQLException {
        try (var c = db.source().getConnection(); var s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + t("events") + " (id VARCHAR(36) PRIMARY KEY, mode VARCHAR(64) NOT NULL, host VARCHAR(64) NOT NULL, state VARCHAR(16) NOT NULL, until_ms BIGINT NOT NULL, heartbeat BIGINT NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + t("hosts") + " (host VARCHAR(64) PRIMARY KEY, event_id VARCHAR(36) NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + t("entries") + " (event_id VARCHAR(36) NOT NULL, player VARCHAR(36) NOT NULL, guild_id VARCHAR(64) NOT NULL, source VARCHAR(64) NOT NULL, world VARCHAR(128) NOT NULL, x DOUBLE NOT NULL, y DOUBLE NOT NULL, z DOUBLE NOT NULL, yaw FLOAT NOT NULL, pitch FLOAT NOT NULL, state VARCHAR(16) NOT NULL, PRIMARY KEY(event_id,player))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + t("players") + " (player VARCHAR(36) PRIMARY KEY, event_id VARCHAR(36) NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + t("results") + " (event_id VARCHAR(36) NOT NULL, guild_id VARCHAR(64) NOT NULL, place_no INT NOT NULL, points BIGINT NOT NULL, deaths INT NOT NULL, reward BIGINT NOT NULL, PRIMARY KEY(event_id,guild_id))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS " + t("commands")
                    + " (event_id VARCHAR(36) NOT NULL, player VARCHAR(36) NOT NULL, batch_text TEXT NOT NULL,"
                    + " state VARCHAR(16) NOT NULL DEFAULT 'PENDING', claim_id VARCHAR(36), claimed_at BIGINT,"
                    + " failed_lines TEXT, PRIMARY KEY(player,event_id))");
            // 轮询按状态过滤、返程按 (event,state) 过滤：补索引避免全表扫描。
            try { s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_season_events_state ON " + t("events") + " (state)"); }
            catch (SQLException ignored) { }
            try { s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_season_entries_event_state ON " + t("entries") + " (event_id,state)"); }
            catch (SQLException ignored) { }
            // 运行中赛事也会查询 state='LEFT' 的待返程记录，单独建 state 索引避免 entries 全表扫描。
            try { s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_season_entries_state ON " + t("entries") + " (state)"); }
            catch (SQLException ignored) { }
        }
    }
    public boolean create(Event event) throws SQLException {
        try (var c = db.source().getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var p = c.prepareStatement("INSERT INTO " + t("hosts") + " VALUES (?,?)")) {
                    p.setString(1,event.host()); p.setString(2,event.id()); p.executeUpdate();
                }
                try (var p = c.prepareStatement("INSERT INTO " + t("events") + " VALUES (?,?,?,?,?,?)")) {
                    p.setString(1,event.id()); p.setString(2,event.mode()); p.setString(3,event.host()); p.setString(4,event.state()); p.setLong(5,event.until()); p.setLong(6,event.heartbeat()); p.executeUpdate();
                }
                c.commit(); return true;
            } catch (SQLException ex) { c.rollback(); throw ex; }
        }
    }
    public List<Event> events() throws SQLException {
        List<Event> result = new ArrayList<>();
        try (var c=db.source().getConnection(); var p=c.prepareStatement("SELECT * FROM " + t("events") + " WHERE state NOT IN ('FINISHED','CANCELLED')"); var r=p.executeQuery()) {
            while(r.next()) result.add(new Event(r.getString("id"),r.getString("mode"),r.getString("host"),r.getString("state"),r.getLong("until_ms"),r.getLong("heartbeat")));
        }
        return result;
    }
    public Event event(String id) throws SQLException {
        try (var c=db.source().getConnection(); var p=c.prepareStatement("SELECT * FROM " + t("events") + " WHERE id=?")) {
            p.setString(1,id);
            try(var r=p.executeQuery()) { return r.next() ? new Event(id,r.getString("mode"),r.getString("host"),r.getString("state"),r.getLong("until_ms"),r.getLong("heartbeat")) : null; }
        }
    }
    public void state(String id, String state, long until) throws SQLException {
        try(var c=db.source().getConnection(); var p=c.prepareStatement("UPDATE " + t("events") + " SET state=?,until_ms=?,heartbeat=? WHERE id=? AND state NOT IN ('FINISHED','CANCELLED')")) {
            p.setString(1,state); p.setLong(2,until); p.setLong(3,System.currentTimeMillis()); p.setString(4,id); p.executeUpdate();
        }
    }
    public void heartbeat(String id) throws SQLException {
        try(var c=db.source().getConnection(); var p=c.prepareStatement("UPDATE " + t("events") + " SET heartbeat=? WHERE id=?")) {
            p.setLong(1,System.currentTimeMillis()); p.setString(2,id); p.executeUpdate();
        }
    }
    /** 玩家仍被另一场赛事占用（players 主键）。占用赛事已终态时，调用方可等返程完成后再重试。 */
    public static final class PlayerBusyException extends SQLException {
        private final String eventId;
        private final String eventState;
        public PlayerBusyException(String eventId, String eventState) {
            super("玩家仍被赛事占用: " + eventId + " (" + eventState + ")");
            this.eventId = eventId;
            this.eventState = eventState;
        }
        public String eventId() { return eventId; }
        public String eventState() { return eventState; }
    }
    /**
     * 报名写入（玩家跨赛事互斥）。
     *
     * <p>同一赛事同一玩家重复调用幂等：插件重启/重载后会再次扫描本地在线成员，报名窗口内跨服转移后
     * 新到子服也可能再次扫描，不能把这些重复扫描报成主键冲突，更不能覆盖第一次报名留下的出发地记录。</p>
     *
     * <p>玩家被别的赛事占用：仍在进行（REGISTERING/PREPARING/RUNNING）则抛 {@link PlayerBusyException}
     * 拒绝；旧赛事已终态但返程尚未完成也抛该异常，由调用方在本场报名窗口内延后重试。若占用指向已不存在的
     * 赛事或已 RETURNED 的名单（孤儿占用），释放后继续报名。</p>
     */
    public void enter(Entry e) throws SQLException {
        for (int attempt = 0; attempt < 3; attempt++) {
            String owner = reservationEvent(e.player());
            if (owner != null) {
                if (owner.equals(e.event())) {
                    Entry existing = entry(e.event(), e.player());
                    if (existing != null && !"RETURNED".equals(existing.state())) return;
                    releaseReservation(e.player(), owner);
                    continue;
                }
                Entry previous = entry(owner, e.player());
                Event blocking = event(owner);
                if (previous == null || "RETURNED".equals(previous.state()) || blocking == null) {
                    releaseReservation(e.player(), owner);
                    continue;
                }
                if ("REGISTERED".equals(previous.state()) && "CANCELLED".equals(blocking.state())
                        && retireExpiredSignup(e.player(), owner)) continue;
                throw new PlayerBusyException(blocking.id(), blocking.state());
            }
            try { insertEntry(e); return; }
            catch (SQLException ex) {
                // 两个子服同时报名同一玩家：PRIMARY KEY 兜底，回到循环按实际占用重新判定（幂等或拒绝）。
                if (!GuildRepository.isDuplicateKey(ex)) throw ex;
                // 返程已释放玩家占用，但历史名单仍保留主键。忽略迟到的同场报名。
                Entry existing = entry(e.event(), e.player());
                if (existing != null && "RETURNED".equals(existing.state())) return;
            }
        }
        throw new SQLException("赛季报名并发冲突，请稍后重试: " + e.event() + " / " + e.player());
    }
    private void insertEntry(Entry e) throws SQLException {
        try(var c=db.source().getConnection()) {
            c.setAutoCommit(false);
            try {
                try(var p=c.prepareStatement("INSERT INTO " + t("players") + " VALUES (?,?)")) {
                    p.setString(1,e.player().toString()); p.setString(2,e.event()); p.executeUpdate();
                }
                // SQLite 已由占用写入取得写锁；MySQL 锁住赛事行，和结束/取消串行化。
                try (var check = c.prepareStatement("SELECT state,until_ms FROM " + t("events")
                        + " WHERE id=?" + (db.isSqlite() ? "" : " FOR UPDATE"))) {
                    check.setString(1, e.event());
                    try (var row = check.executeQuery()) {
                        if (!row.next() || !"REGISTERING".equals(row.getString(1))
                                || row.getLong(2) <= System.currentTimeMillis()) {
                            c.rollback();
                            return;
                        }
                    }
                }
                try(var p=c.prepareStatement("INSERT INTO " + t("entries") + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                    p.setString(1,e.event()); p.setString(2,e.player().toString()); p.setString(3,e.guild()); p.setString(4,e.source()); p.setString(5,e.world());
                    p.setDouble(6,e.x()); p.setDouble(7,e.y()); p.setDouble(8,e.z()); p.setFloat(9,e.yaw()); p.setFloat(10,e.pitch()); p.setString(11,e.state());
                    p.executeUpdate();
                }
                c.commit();
            } catch(Exception ex) { c.rollback(); throw ex; }
        }
    }
    private String reservationEvent(UUID player) throws SQLException {
        try(var c=db.source().getConnection(); var p=c.prepareStatement("SELECT event_id FROM " + t("players") + " WHERE player=?")) {
            p.setString(1,player.toString());
            try(var r=p.executeQuery()) { return r.next()?r.getString(1):null; }
        }
    }
    /** 释放指向已不存在赛事/已 RETURNED 名单的孤儿占用，并同步把旧名单标成终态。 */
    private void releaseReservation(UUID player, String eventId) throws SQLException {
        try(var c=db.source().getConnection()) {
            c.setAutoCommit(false);
            try {
                try(var p=c.prepareStatement("DELETE FROM " + t("players") + " WHERE player=? AND event_id=?")) {
                    p.setString(1,player.toString()); p.setString(2,eventId); p.executeUpdate();
                }
                try(var p=c.prepareStatement("UPDATE " + t("entries") + " SET state='RETURNED' WHERE event_id=? AND player=?")) {
                    p.setString(1,eventId); p.setString(2,player.toString()); p.executeUpdate();
                }
                c.commit();
            } catch(SQLException ex) { c.rollback(); throw ex; }
        }
    }
    public List<Entry> entries(String event) throws SQLException {
        List<Entry> result=new ArrayList<>();
        try(var c=db.source().getConnection(); var p=c.prepareStatement("SELECT * FROM " + t("entries") + " WHERE event_id=?")) {
            p.setString(1,event);
            try(var r=p.executeQuery()) { while(r.next()) { Entry e = entry(r); if (e != null) result.add(e); } }
        }
        return result;
    }
    private Entry entry(ResultSet r) throws SQLException {
        UUID player;
        try {
            player = UUID.fromString(r.getString("player"));
        } catch (IllegalArgumentException e) {
            // 一行脏数据不能让整个赛季轮询永久失败（否则所有子服都无法推进）。
            return null;
        }
        return new Entry(r.getString("event_id"),player,r.getString("guild_id"),r.getString("source"),r.getString("world"),r.getDouble("x"),r.getDouble("y"),r.getDouble("z"),r.getFloat("yaw"),r.getFloat("pitch"),r.getString("state"));
    }
    // 仅取消且未确认入场的过期报名。已入场、离场、托管、普通战返程和新近取消都继续保护。
    private String expiredSignup(String row) {
        return row + ".state='REGISTERED' AND EXISTS (SELECT 1 FROM " + t("events")
                + " expired WHERE expired.id=" + row + ".event_id AND expired.state='CANCELLED'"
                + " AND expired.heartbeat>0 AND expired.heartbeat<? AND expired.until_ms>0 AND expired.until_ms<?)"
                + " AND NOT EXISTS (SELECT 1 FROM `" + db.t("guild_war_escrow") + "` gear WHERE gear.player_uuid=" + row + ".player)"
                + " AND NOT EXISTS (SELECT 1 FROM `" + db.t("guild_war_origins") + "` orig WHERE orig.player_uuid=" + row + ".player)";
    }

    /** 轮询只读。下一次报名才按旧赛事与玩家精确释放，并在同一事务中复核状态。 */
    private boolean retireExpiredSignup(UUID player, String eventId) throws SQLException {
        long cutoff = System.currentTimeMillis() - RETURN_GRACE_MS;
        String rows = t("entries");
        try (var c = db.source().getConnection()) {
            c.setAutoCommit(false);
            try (var update = c.prepareStatement("UPDATE " + rows
                    + " SET state='RETURNED' WHERE event_id=? AND player=? AND " + expiredSignup(rows));
                 var release = c.prepareStatement("DELETE FROM " + t("players") + " WHERE event_id=? AND player=?")) {
                update.setString(1, eventId);
                update.setString(2, player.toString());
                update.setLong(3, cutoff);
                update.setLong(4, cutoff);
                if (update.executeUpdate() != 1) { c.rollback(); return false; }
                release.setString(1, eventId);
                release.setString(2, player.toString());
                if (release.executeUpdate() != 1) { c.rollback(); return false; }
                c.commit();
                return true;
            } catch (SQLException error) {
                c.rollback();
                throw error;
            } finally { c.setAutoCommit(true); }
        }
    }

    /**
     * 待返程名单：赛事已结束，或玩家已离场（{@code LEFT}，如提前淘汰/主动退出）但尚未送回出发服。
     *
     * <p>包含运行中赛事的 {@code LEFT} 行，才能让提前淘汰的队伍在比赛继续时也能完成跨服返程，
     * 而不是卡在承办服旁观到整场结束。</p>
     */
    public List<Entry> pendingReturns() throws SQLException {
        List<Entry> result=new ArrayList<>();
        // 拆成两段可走索引的查询再 UNION 去重（LEFT 行可能同时属于已结束赛事）：
        // 1) 已结束/取消赛事里还没 RETURNED 的记录；2) 任何赛事里已离场（LEFT）的记录。
        String sql="SELECT e.* FROM " + t("entries") + " e JOIN " + t("events") + " s ON s.id=e.event_id"
                + " WHERE s.state IN ('FINISHED','CANCELLED') AND e.state<>'RETURNED' AND NOT (" + expiredSignup("e") + ")"
                + " UNION SELECT e.* FROM " + t("entries") + " e WHERE e.state='LEFT'";
        long cutoff = System.currentTimeMillis() - RETURN_GRACE_MS;
        try(var c=db.source().getConnection(); var p=c.prepareStatement(sql)) {
            p.setLong(1,cutoff);
            p.setLong(2,cutoff);
            try (var r=p.executeQuery()) {
                while(r.next()) { Entry e = entry(r); if (e != null) result.add(e); }
            }
        }
        return result;
    }
    public Entry entry(String event, UUID player) throws SQLException {
        try(var c=db.source().getConnection(); var p=c.prepareStatement("SELECT * FROM " + t("entries") + " WHERE event_id=? AND player=?")) {
            p.setString(1,event); p.setString(2,player.toString());
            try(var r=p.executeQuery()) { return r.next() ? entry(r) : null; }
        }
    }

    /** 赛后统一集合点：只改写仍在场内的记录；已 LEFT（提前淘汰/退出、正在返程）的保持原出发地。 */
    public void destination(String id, String server, String world, ArenaDestination pos) throws SQLException {
        try(var c=db.source().getConnection(); var p=c.prepareStatement("UPDATE " + t("entries") + " SET source=?,world=?,x=?,y=?,z=?,yaw=?,pitch=? WHERE event_id=? AND state<>'RETURNED' AND state<>'LEFT'")) {
            p.setString(1,server); p.setString(2,world); p.setDouble(3,pos.x()); p.setDouble(4,pos.y()); p.setDouble(5,pos.z()); p.setFloat(6,pos.yaw()); p.setFloat(7,pos.pitch()); p.setString(8,id); p.executeUpdate();
        }
    }
    public record ArenaDestination(double x,double y,double z,float yaw,float pitch) {}

    public void entryState(String id, UUID player, String state) throws SQLException {
        // 跨服回调可能乱序，在同一条 UPDATE 中阻止迟到的入场或离场覆盖返程进度。
        String guard = switch (state) {
            case "ADMITTED" -> " AND state='REGISTERED'";
            case "LEFT" -> " AND state IN ('REGISTERED','ADMITTED')";
            case "RETURNED" -> "";
            default -> throw new IllegalArgumentException("未知赛季名单目标状态: " + state);
        };
        try(var c=db.source().getConnection()) {
            c.setAutoCommit(false);
            try {
                try(var p=c.prepareStatement("UPDATE " + t("entries") + " SET state=? WHERE event_id=? AND player=?" + guard)) {
                    p.setString(1,state); p.setString(2,id); p.setString(3,player.toString()); p.executeUpdate();
                }
                if("RETURNED".equals(state)) try(var release=c.prepareStatement("DELETE FROM " + t("players") + " WHERE player=? AND event_id=?")) {
                    release.setString(1,player.toString()); release.setString(2,id); release.executeUpdate();
                }
                c.commit();
            } catch (SQLException e) { c.rollback(); throw e; }
            finally { c.setAutoCommit(true); }
        }
    }
    public record Prize(String event, UUID player, String commands) {}
    public record Claim(Prize prize, UUID token) {}

    private String eligible(String row) {
        return row + ".state='PENDING' AND EXISTS (SELECT 1 FROM " + t("entries")
                + " e WHERE e.event_id=" + row + ".event_id AND e.player=" + row + ".player AND e.state='RETURNED')"
                + " AND NOT EXISTS (SELECT 1 FROM " + t("players") + " s WHERE s.player=" + row + ".player)"
                + " AND NOT EXISTS (SELECT 1 FROM `" + db.t("guild_war_escrow") + "` w WHERE w.player_uuid=" + row + ".player)"
                + " AND NOT EXISTS (SELECT 1 FROM `" + db.t("guild_war_origins") + "` o WHERE o.player_uuid=" + row + ".player)";
    }

    /** 只在返程完成、没有待恢复背包时发奖。按在线玩家批量查询，避免遍历离线积压。 */
    public List<Prize> readyPrizes(List<UUID> online) throws SQLException {
        List<Prize> result = new ArrayList<>();
        for (int i = 0; i < online.size(); i += 500) {
            var ids = online.subList(i, Math.min(i + 500, online.size()));
            String sql = "SELECT q.event_id,q.player,q.batch_text FROM " + t("commands") + " q WHERE " + eligible("q")
                    + " AND q.player IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
            try (var c = db.source().getConnection(); var p = c.prepareStatement(sql)) {
                for (int j = 0; j < ids.size(); j++) p.setString(j + 1, ids.get(j).toString());
                try (var r = p.executeQuery()) {
                    while (r.next()) result.add(new Prize(r.getString(1), UUID.fromString(r.getString(2)), r.getString(3)));
                }
            }
        }
        return result;
    }

    /** 原子认领并复查托管状态。旧回调必须携带本次令牌，不能释放其他子服的新认领。 */
    public Claim claim(Prize prize) throws SQLException {
        Claim claim = new Claim(prize, UUID.randomUUID());
        String table = t("commands");
        String sql = "UPDATE " + table + " SET state='PROCESSING',claim_id=?,claimed_at=?"
                + " WHERE event_id=? AND player=? AND " + eligible(table);
        try (var c = db.source().getConnection(); var p = c.prepareStatement(sql)) {
            p.setString(1, claim.token().toString());
            p.setLong(2, System.currentTimeMillis());
            p.setString(3, prize.event());
            p.setString(4, prize.player().toString());
            return p.executeUpdate() == 1 ? claim : null;
        }
    }

    /** 仅在还没有调用过外部命令时允许退回。 */
    public boolean release(Claim claim) throws SQLException {
        return resolve(claim, "UPDATE " + t("commands") + " SET state='PENDING',claim_id=NULL,claimed_at=NULL", null);
    }

    /** 命令被接受后移出队列。部分失败保留原始命令及失败行号，避免重放已成功的发放。 */
    public boolean complete(Claim claim, List<Integer> failed) throws SQLException {
        if (failed.isEmpty()) return resolve(claim, "DELETE FROM " + t("commands"), null);
        return resolve(claim, "UPDATE " + t("commands") + " SET state='REVIEW',failed_lines=?", failed.toString());
    }

    private boolean resolve(Claim claim, String action, String failed) throws SQLException {
        String sql = action + " WHERE event_id=? AND player=? AND state='PROCESSING' AND claim_id=?";
        try (var c = db.source().getConnection(); var p = c.prepareStatement(sql)) {
            int index = 1;
            if (failed != null) p.setString(index++, failed);
            p.setString(index++, claim.prize().event());
            p.setString(index++, claim.prize().player().toString());
            p.setString(index, claim.token().toString());
            return p.executeUpdate() == 1;
        }
    }

    private void enqueue(Connection c, String event, Map<UUID, String> commands) throws SQLException {
        if (commands.isEmpty()) return;
        try (var p = c.prepareStatement("INSERT INTO " + t("commands") + " (event_id,player,batch_text) VALUES (?,?,?)")) {
            for (var item : commands.entrySet()) {
                p.setString(1, event);
                p.setString(2, item.getKey().toString());
                p.setString(3, item.getValue());
                p.addBatch();
            }
            p.executeBatch();
        }
    }

    public void finish(String id, List<SeasonBattle.Standing> ranks, Map<Integer,Long> rewards, boolean cancelled) throws SQLException {
        finish(id, ranks, rewards, cancelled, Map.of());
    }
    /** 排名、公共资金、个人奖励队列与终态同事务提交，重试不会重复奖励。 */
    public boolean finish(String id, List<SeasonBattle.Standing> ranks, Map<Integer,Long> rewards, boolean cancelled,
                          Map<UUID, String> commands) throws SQLException {
        try(var c=db.source().getConnection()) {
            c.setAutoCommit(false);
            try {
                try(var p=c.prepareStatement("UPDATE " + t("events") + " SET state=? WHERE id=? AND state NOT IN ('FINISHED','CANCELLED')")) {
                    p.setString(1,cancelled?"CANCELLED":"FINISHED"); p.setString(2,id);
                    if(p.executeUpdate()!=1) { c.rollback(); return false; }
                }
                if (!cancelled) enqueue(c, id, commands);
                if(!cancelled) for(var rank:ranks) {
                    long reward=rewards.getOrDefault(rank.rank(),0L);
                    try(var p=c.prepareStatement("INSERT INTO " + t("results") + " VALUES (?,?,?,?,?,?)")) {
                        p.setString(1,id); p.setString(2,rank.guildId()); p.setInt(3,rank.rank()); p.setLong(4,rank.points()); p.setInt(5,rank.deaths()); p.setLong(6,reward); p.executeUpdate();
                    }
                    try(var p=c.prepareStatement("UPDATE `"+db.t("guilds")+"` SET points=points+? WHERE guild_id=?")) {
                        p.setLong(1,reward); p.setString(2,rank.guildId()); p.executeUpdate();
                    }
                }
                try(var p=c.prepareStatement("DELETE FROM " + t("hosts") + " WHERE event_id=?")) { p.setString(1,id); p.executeUpdate(); }
                c.commit();
                return true;
            } catch(Exception e) { c.rollback(); throw e; }
        }
    }
}
