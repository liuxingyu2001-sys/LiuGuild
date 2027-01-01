package com.liu.liuguild.war;

import com.liu.liuguild.db.*;
import com.liu.liuguild.model.Guild;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class SeasonRepositoryTest {
    @TempDir Path temp;
    Database db; SeasonRepository repo; GuildRepository guilds;
    @BeforeEach void setup() throws Exception {
        DbConfig config=new DbConfig(); config.type="sqlite"; config.sqliteFile=temp.resolve("season.db").toString();
        db=new Database(config,Logger.getLogger("SeasonTest")); db.init();
        repo=new SeasonRepository(db); repo.init(); guilds=new GuildRepository(db);
    }
    @AfterEach void close() { db.shutdown(); }
    @Test void commandPrizesWaitForReturnAndOnlyOneServerCanClaim() throws Exception {
        UUID player = UUID.randomUUID();
        UUID teammate = UUID.randomUUID();
        SeasonBattle battle = new SeasonBattle();
        battle.register("g", List.of(player, teammate), 1);
        battle.register("other", List.of(UUID.randomUUID()), 1);
        battle.start(1, 10000);
        battle.eliminate(player, 2);
        var ranks = List.of(new SeasonBattle.Standing("g",1,10,0,1));
        var commands = battle.commandRewards(ranks, Map.of(1,List.of("first","second")));
        assertEquals(Map.of(player,"first\nsecond",teammate,"first\nsecond"), commands);
        repo.create(event("one"));
        repo.enter(new SeasonRepository.Entry("one",player,"g","fb","lobby",1,2,3,45,6,"ADMITTED"));
        assertTrue(repo.finish("one",ranks,Map.of(),false,commands));
        assertTrue(repo.readyPrizes(List.of(player)).isEmpty());
        repo.entryState("one",player,"RETURNED");
        var other = new SeasonRepository(db);
        var prize = other.readyPrizes(List.of(player)).getFirst();
        assertEquals("first\nsecond",prize.commands());
        var first = repo.claim(prize);
        assertNotNull(first);
        assertNull(other.claim(prize));
        assertTrue(repo.release(first));
        var second = other.claim(prize);
        assertNotNull(second);
        assertFalse(repo.release(first), "迟到的退回不能覆盖第二次认领");
        assertFalse(repo.complete(first, List.of()));
        assertTrue(other.complete(second, List.of()));
        assertFalse(repo.finish("one",ranks,Map.of(),false,commands));
        assertTrue(repo.readyPrizes(List.of(player)).isEmpty());
        repo.create(event("two"));
        assertTrue(repo.finish("two",ranks,Map.of(),true,commands));
        assertFalse(repo.finish("two",ranks,Map.of(),false,commands));
        assertEquals(0, commandRows("two"));
    }
    private int commandRows(String event) throws Exception {
        try (var c = db.source().getConnection();
             var ps = c.prepareStatement("SELECT COUNT(*) FROM " + db.t("season_commands") + " WHERE event_id=?")) {
            ps.setString(1, event);
            try (var rs = ps.executeQuery()) { assertTrue(rs.next()); return rs.getInt(1); }
        }
    }

    @Test void claimsRecheckEscrowAndRaceAcrossServers() throws Exception {
        UUID id = UUID.randomUUID();
        repo.create(event("one"));
        repo.enter(new SeasonRepository.Entry("one", id, "g", "99", "lobby", 0, 1, 0, 0, 0, "ADMITTED"));
        repo.entryState("one", id, "RETURNED");
        repo.finish("one", List.of(new SeasonBattle.Standing("g",1,2,1,0)), Map.of(), false, Map.of(id,"test {player}"));
        var prize = repo.readyPrizes(List.of(id)).getFirst();
        // 用独立连接模拟另一子服，不能占着 SQLite 池里唯一的连接再调用本地仓储。
        try (var c = java.sql.DriverManager.getConnection(db.config().jdbcUrl()); var s = c.createStatement()) {
            s.executeUpdate("INSERT INTO " + db.t("guild_war_escrow")
                    + " (player_uuid,server_id,war_id) VALUES ('" + id + "','zy','new')");
            assertTrue(repo.readyPrizes(List.of(id)).isEmpty());
            assertNull(repo.claim(prize));
            s.executeUpdate("DELETE FROM " + db.t("guild_war_escrow") + " WHERE player_uuid='" + id + "'");
            s.executeUpdate("INSERT INTO " + db.t("guild_war_origins")
                    + " (player_uuid,source_server,war_id,world) VALUES ('" + id + "','99','new','world')");
            assertNull(repo.claim(prize));
            s.executeUpdate("DELETE FROM " + db.t("guild_war_origins") + " WHERE player_uuid='" + id + "'");
        }
        repo.create(event("two"));
        repo.enter(new SeasonRepository.Entry("two", id, "g", "99", "lobby", 0, 1, 0, 0, 0, "REGISTERED"));
        assertNull(repo.claim(prize));
        repo.entryState("two", id, "RETURNED");
        var gate = new java.util.concurrent.CyclicBarrier(2);
        var remoteDb = new Database(db.config(), Logger.getLogger("RemoteSeasonTest"));
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            remoteDb.init();
            var remote = new SeasonRepository(remoteDb);
            remote.init();
            var tasks = List.of(repo, remote).stream().<java.util.concurrent.Callable<SeasonRepository.Claim>>map(store -> () -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return store.claim(prize);
            }).toList();
            int claims = 0;
            for (var result : pool.invokeAll(tasks)) if (result.get() != null) claims++;
            assertEquals(1, claims);
        } finally {
            remoteDb.shutdown();
        }
        assertEquals(1, commandRows("one"), "未确认执行结果时保留记录");
        assertTrue(new SeasonRepository(db).readyPrizes(List.of(id)).isEmpty());
    }
    private SeasonRepository.Event event(String id) { return new SeasonRepository.Event(id,"season","zy","REGISTERING",Long.MAX_VALUE,100); }
    @Test void hostCannotBeDoubleBookedAndCancellationReleasesIt() throws Exception {
        assertTrue(repo.create(event("one")));
        assertThrows(java.sql.SQLException.class,()->repo.create(event("two")));
        assertNull(repo.event("two"));
        repo.finish("one",List.of(),Map.of(),true);
        assertEquals("CANCELLED",repo.event("one").state());
        assertTrue(repo.create(event("two")));
    }
    @Test void leftEntryIsReturnableWhileEventStillRunning() throws Exception {
        repo.create(event("one"));
        UUID uuid=UUID.randomUUID();
        repo.enter(new SeasonRepository.Entry("one",uuid,"g","fb","lobby",1,2,3,45,6,"ADMITTED"));
        assertTrue(repo.pendingReturns().isEmpty(),"未离场不返程");
        // 提前淘汰/主动退出：赛事还在 RUNNING，但 entry 已 LEFT，必须立即进入返程队列
        repo.entryState("one",uuid,"LEFT");
        var returns=repo.pendingReturns();
        assertEquals(1,returns.size());
        assertEquals(uuid,returns.getFirst().player());
        assertEquals("fb",returns.getFirst().source());
        repo.entryState("one",uuid,"RETURNED");
        assertTrue(repo.pendingReturns().isEmpty(),"已返程不再重复处理");
    }
    @Test void lateCallbacksCannotUndoDepartureOrReturn() throws Exception {
        repo.create(event("one"));
        UUID player = UUID.randomUUID();
        repo.enter(new SeasonRepository.Entry("one",player,"g","fb","lobby",1,2,3,45,6,"REGISTERED"));
        repo.entryState("one",player,"ADMITTED");
        assertEquals("ADMITTED", repo.entry("one",player).state());
        repo.entryState("one",player,"LEFT");
        repo.entryState("one",player,"ADMITTED");
        assertEquals(1, repo.pendingReturns().size());
        repo.entryState("one",player,"RETURNED");
        repo.entryState("one",player,"LEFT");
        assertTrue(repo.pendingReturns().isEmpty());
        assertEquals("RETURNED", repo.entry("one",player).state());
    }
    @Test void registrationAfterReturnDoesNotReopenEntryOrReservePlayer() throws Exception {
        repo.create(event("one"));
        UUID player = UUID.randomUUID();
        var first = new SeasonRepository.Entry("one",player,"g","fb","lobby",1,2,3,45,6,"REGISTERED");
        repo.enter(first);
        repo.entryState("one",player,"RETURNED");
        repo.enter(first);
        assertEquals("RETURNED", repo.entry("one",player).state());
        repo.create(new SeasonRepository.Event("two","season","fb","REGISTERING",Long.MAX_VALUE,100));
        repo.enter(new SeasonRepository.Entry("two",player,"g","99","world",4,5,6,0,0,"REGISTERED"));
        assertNotNull(repo.entry("two",player));
    }
    @Test void entriesAndReturnCoordinatesSurviveRestart() throws Exception {
        repo.create(event("one")); UUID uuid=UUID.randomUUID();
        var entry=new SeasonRepository.Entry("one",uuid,"g","99","world",1,2,3,45,6,"REGISTERED");
        repo.enter(entry);
        assertEquals(List.of(entry),new SeasonRepository(db).entries("one"));
        assertTrue(repo.pendingReturns().isEmpty());
        repo.create(new SeasonRepository.Event("two","season","fb","REGISTERING",Long.MAX_VALUE,100));
        assertThrows(java.sql.SQLException.class, () -> repo.enter(new SeasonRepository.Entry("two",uuid,"g","99","world",1,2,3,45,6,"REGISTERED")));
        repo.finish("one",List.of(),Map.of(),true);
        assertEquals(List.of(entry),repo.pendingReturns());
        repo.entryState("one",uuid,"RETURNED");
        assertTrue(repo.pendingReturns().isEmpty());
        repo.enter(new SeasonRepository.Entry("two",uuid,"g","99","world",1,2,3,45,6,"REGISTERED"));
    }
    @Test void sameEventReRegistrationIsIdempotent() throws Exception {
        repo.create(event("one")); UUID uuid=UUID.randomUUID();
        var first=new SeasonRepository.Entry("one",uuid,"g","99","world",1,2,3,45,6,"REGISTERED");
        repo.enter(first);
        // 插件重启/重载或跨服转移后再次扫描到同一玩家：不能主键冲突，也不能覆盖第一次留下的出发地记录
        assertDoesNotThrow(() -> repo.enter(new SeasonRepository.Entry("one",uuid,"g","fb","other",9,9,9,0,0,"REGISTERED")));
        assertEquals(List.of(first),repo.entries("one"));
        // 同一玩家仍占着本赛事：另一个赛事不能同时报名
        repo.create(new SeasonRepository.Event("two","season","fb","REGISTERING",Long.MAX_VALUE,100));
        assertThrows(java.sql.SQLException.class, () -> repo.enter(new SeasonRepository.Entry("two",uuid,"g","99","world",1,2,3,45,6,"REGISTERED")));
    }
    @Test void nextSeasonRetriesAfterTerminalEventFinishUntilReturned() throws Exception {
        repo.create(event("one")); UUID uuid=UUID.randomUUID();
        repo.enter(new SeasonRepository.Entry("one",uuid,"g","99","world",1,2,3,45,6,"ADMITTED"));
        repo.entryState("one",uuid,"LEFT");
        repo.finish("one",List.of(),Map.of(),false);
        repo.create(new SeasonRepository.Event("two","season","fb","REGISTERING",Long.MAX_VALUE,100));
        // 旧赛季已结算但该玩家还没完成返程：占用仍在，报名方要知道是“终态待返程”而不是永远失败
        var busy=assertThrows(SeasonRepository.PlayerBusyException.class,
                () -> repo.enter(new SeasonRepository.Entry("two",uuid,"g","fb","world",4,5,6,0,0,"REGISTERED")));
        assertEquals("one",busy.eventId());
        assertEquals("FINISHED",busy.eventState());
        assertEquals(1,repo.pendingReturns().size(),"旧名单仍应进入返程队列");
        repo.entryState("one",uuid,"RETURNED");
        assertDoesNotThrow(() -> repo.enter(new SeasonRepository.Entry("two",uuid,"g","fb","world",4,5,6,0,0,"REGISTERED")));
        assertEquals(1,repo.entries("two").size());
    }
    @Test void orphanReservationIsReleasedInsteadOfBlockingForever() throws Exception {
        repo.create(event("one")); UUID uuid=UUID.randomUUID();
        repo.enter(new SeasonRepository.Entry("one",uuid,"g","99","world",1,2,3,45,6,"REGISTERED"));
        // 模拟手工删除赛事行而 players 占用行残留：新赛事必须能释放死占用并正常报名
        try(var c=db.source().getConnection(); var p=c.prepareStatement("DELETE FROM `"+db.t("season_events")+"` WHERE id=?")) {
            p.setString(1,"one"); assertEquals(1,p.executeUpdate());
        }
        repo.create(new SeasonRepository.Event("two","season","fb","REGISTERING",Long.MAX_VALUE,100));
        assertDoesNotThrow(() -> repo.enter(new SeasonRepository.Entry("two",uuid,"g","fb","world",4,5,6,0,0,"REGISTERED")));
        assertEquals(1,repo.entries("two").size());
    }
    @Test void failedRewardWriteRollsBackWholeSettlement() throws Exception {
        repo.create(event("one"));
        var duplicate=List.of(new SeasonBattle.Standing("g",1,2,0,1),new SeasonBattle.Standing("g",1,2,0,1));
        assertThrows(java.sql.SQLException.class, () -> repo.finish("one",duplicate,Map.of(1,1L),false,
                Map.of(UUID.randomUUID(),"reward")));
        assertEquals(0, commandRows("one"));
        assertEquals("REGISTERING",repo.event("one").state());
        assertThrows(java.sql.SQLException.class, () -> repo.create(event("blocked")));
        repo.finish("one",List.of(new SeasonBattle.Standing("g",1,2,0,1)),Map.of(),false);
        assertEquals("FINISHED",repo.event("one").state());
    }

    @Test void unifiedDestinationPersistsAcrossServers() throws Exception {
        repo.create(event("one")); UUID player=UUID.randomUUID();
        repo.enter(new SeasonRepository.Entry("one",player,"g","99","old",1,2,3,4,5,"ADMITTED"));
        repo.destination("one","fb","lobby",new SeasonRepository.ArenaDestination(10,70,20,90,0));
        repo.finish("one",List.of(),Map.of(),false);
        var entry=repo.pendingReturns().getFirst();
        assertEquals("fb",entry.source()); assertEquals("lobby",entry.world()); assertEquals(70,entry.y());
    }

    @Test void rankingRewardsAreAtomicAndIdempotent() throws Exception {
        Guild g=new Guild("guild","Guild","TAG",UUID.randomUUID(),"Leader","","",false,1,1,0,1,0,0,0,"test",1,"default");
        guilds.insertGuild(g); repo.create(event("one"));
        var ranks=List.of(new SeasonBattle.Standing("guild",1,10,2,1));
        repo.finish("one",ranks,Map.of(1,5000L),false);
        repo.finish("one",ranks,Map.of(1,5000L),false);
        assertEquals(5000,guilds.loadGuild("guild").points());
        assertEquals("FINISHED",repo.event("one").state());
        repo.state("one","RUNNING",500);
        assertEquals("FINISHED",repo.event("one").state());
    }

    @Test void seasonFundsAreIndependentOfTheSharedMatchLimit() throws Exception {
        var mode = new com.liu.liuguild.config.WarMode();
        Guild guild = new Guild("g","Team","TAG",UUID.randomUUID(),"Leader","","",false,1,1,0,1,0,0,0,"test",1,"default");
        guilds.insertGuild(guild);
        long day = 100;
        assertEquals(600, guilds.grantDailyCapped("g", mode.loseGuildFunds, day, mode.dailyGuildFundsCap, true));
        for (int i = 0; i < 3; i++) {
            assertEquals(3000, guilds.grantDailyCapped("g", mode.winGuildFunds, day, mode.dailyGuildFundsCap, true));
        }
        assertEquals(2400, guilds.grantDailyCapped("g", mode.winGuildFunds, day, mode.dailyGuildFundsCap, true));
        repo.create(event("one"));
        repo.finish("one", List.of(new SeasonBattle.Standing("g", 1, 10, 0, 1)), mode.rankRewards, false);
        assertEquals(0, guilds.grantDailyCapped("g", mode.winGuildFunds, day, mode.dailyGuildFundsCap, true));
        assertEquals(42000, guilds.loadGuild("g").points());
    }

    @Test void delayedRegistrationCannotReserveOrReturnPlayersAfterWindow() throws Exception {
        UUID id = UUID.randomUUID();
        repo.create(event("one"));
        var entry = new SeasonRepository.Entry("one",id,"g","fb","spawn",1,2,3,0,0,"REGISTERED");
        repo.state("one","REGISTERING",1);
        repo.enter(entry);
        assertNull(repo.entry("one",id));
        repo.state("one","PREPARING",Long.MAX_VALUE);
        repo.enter(entry);
        assertNull(repo.entry("one",id));
        repo.finish("one",List.of(),Map.of(),true);
        repo.enter(entry);
        assertTrue(repo.pendingReturns().isEmpty());
        repo.create(event("new"));
        repo.enter(new SeasonRepository.Entry("new",id,"g","fb","spawn",1,2,3,0,0,"REGISTERED"));
        assertNotNull(repo.entry("new",id));
    }

    @Test void cancelledSignupExpiresWithoutTeleportOrBulkWrites() throws Exception {
        cancelledCase(db, repo);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="liuguild.localSeasonTest",matches="true")
    void localMysqlCancellation() throws Exception {
        var config=new DbConfig();
        config.type="mysql";
        config.host="127.0.0.1";
        config.port=39842;
        config.database="guild_season_lab";
        config.tablePrefix="case"+Long.toString(System.nanoTime(),36);
        var test=new Database(config,Logger.getLogger("SeasonTest"));
        try {
            test.init();
            var store=new SeasonRepository(test);
            store.init();
            cancelledCase(test,store);
        } finally { test.shutdown(); }
    }

    static void cancelledCase(Database db, SeasonRepository repo) throws Exception {
        long now=System.currentTimeMillis();
        String old=UUID.randomUUID().toString(), fresh=UUID.randomUUID().toString();
        var plain=UUID.randomUUID();
        var protectedPlayer=UUID.randomUUID();
        var returning=UUID.randomUUID();
        var admitted=UUID.randomUUID();
        var left=UUID.randomUUID();
        repo.create(new SeasonRepository.Event(old,"season","zy","REGISTERING",now+60000,now));
        for(var id:List.of(plain, protectedPlayer, returning, admitted, left))
            repo.enter(new SeasonRepository.Entry(old,id,"g","zy","world",1,2,3,0,0,"REGISTERED"));
        repo.entryState(old,admitted,"ADMITTED");
        repo.entryState(old,left,"LEFT");
        repo.finish(old,List.of(),Map.of(),true);
        assertEquals(5,repo.pendingReturns().size());
        try(var c=db.source().getConnection(); var s=c.createStatement()) {
            s.executeUpdate("INSERT INTO "+db.t("guild_war_escrow")+" (player_uuid,server_id,war_id) VALUES ('"+protectedPlayer+"','zy','w')");
            s.executeUpdate("INSERT INTO "+db.t("guild_war_origins")+" (player_uuid,source_server,war_id,world) VALUES ('"+returning+"','zy','w','world')");
            s.executeUpdate("UPDATE "+db.t("season_events")+" SET heartbeat=100,until_ms=100 WHERE id='"+old+"'");
        }
        var pending = repo.pendingReturns().stream().map(SeasonRepository.Entry::player).toList();
        assertEquals(4,pending.size());
        assertFalse(pending.contains(plain));
        assertEquals("REGISTERED",repo.entry(old,plain).state());
        repo.create(new SeasonRepository.Event(fresh,"season","zy","REGISTERING",now+60000,now));
        for(var id:List.of(protectedPlayer, returning, admitted, left)) {
            assertTrue(pending.contains(id));
            assertThrows(SeasonRepository.PlayerBusyException.class,()->repo.enter(
                    new SeasonRepository.Entry(fresh,id,"g","zy","world",1,2,3,0,0,"REGISTERED")));
        }
        repo.enter(new SeasonRepository.Entry(fresh,plain,"g","zy","world",1,2,3,0,0,"REGISTERED"));
        assertEquals("RETURNED",repo.entry(old,plain).state());
        assertEquals("REGISTERED",repo.entry(fresh,plain).state());
        repo.entryState(old,plain,"LEFT");
        assertEquals("RETURNED",repo.entry(old,plain).state());
        assertEquals(4,repo.pendingReturns().size());
    }
}
