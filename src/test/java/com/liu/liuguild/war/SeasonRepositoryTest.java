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
        assertThrows(java.sql.SQLException.class, () -> repo.finish("one",duplicate,Map.of(1,1L),false));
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
}
