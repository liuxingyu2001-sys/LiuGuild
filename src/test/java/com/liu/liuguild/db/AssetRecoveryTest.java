package com.liu.liuguild.db;

import com.liu.liuguild.config.WarehouseSettings;
import com.liu.liuguild.db.PaymentLedger.Order;
import com.liu.liuguild.model.Guild;
import com.liu.liuguild.model.GuildMember;
import com.liu.liuguild.model.GuildRank;
import com.liu.liuguild.warehouse.WarehouseRepository;
import com.liu.liuguild.warehouse.WarehouseRepository.Transfer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class AssetRecoveryTest {
    @TempDir Path temp;
    private Database db;
    private GuildRepository guilds;
    private WarehouseRepository warehouse;
    private PaymentLedger ledger;
    private final UUID player = UUID.randomUUID();
    private final Map<Integer, WarehouseRepository.Stored> items =
            Map.of(0, new WarehouseRepository.Stored("opaque", 3));

    @BeforeEach void setup() throws Exception {
        DbConfig config = new DbConfig();
        config.type = "sqlite";
        config.sqliteFile = temp.resolve("assets.db").toString();
        db = new Database(config, Logger.getLogger("AssetRecovery"));
        db.init();
        guilds = new GuildRepository(db);
        guilds.insertGuildWithLeader(new Guild("g","Guild","TAG",player,"Leader","","",false,
                1,1,0,1,0,0,0,"test",1,"default"),
                new GuildMember(player,"Leader","g",GuildRank.LEADER,1,0,0,0));
        warehouse = new WarehouseRepository(db);
        warehouse.loadSnapshot("g");
        ledger = new PaymentLedger(db);
    }

    @AfterEach void stop() { db.shutdown(); }

    private Transfer transfer(String id) { return new Transfer(player,"same-session",id,"before","after"); }

    @Test void failedTransferCannotBeMistakenForAnotherPlayersCommit() throws Exception {
        assertFalse(warehouse.save("g", 1, items, transfer("a"), false));
        assertTrue(warehouse.save("g", 0, items));
        assertTrue(warehouse.save("g", 1, Map.of()));
        assertNull(warehouse.loadPending(player));
    }

    @Test void laterGuildChangesDoNotEraseCommittedTransfer() throws Exception {
        assertTrue(warehouse.save("g", 0, items, transfer("a"), false));
        assertTrue(warehouse.save("g", 1, Map.of()));
        var restarted = new WarehouseRepository(db);
        assertEquals("READY", restarted.loadPending(player).phase());
        assertTrue(restarted.claim(player, "a"));
        assertFalse(warehouse.claim(player, "a"));
        assertEquals("APPLYING", restarted.loadPending(player).phase());
    }

    @Test void pendingCannotBeOverwrittenOrDeletedByEarlierOperation() throws Exception {
        assertTrue(warehouse.save("g", 0, items, transfer("a"), false));
        assertThrows(SQLException.class, () -> warehouse.save("g", 1, Map.of(), transfer("b"), false));
        assertEquals(items, warehouse.loadSnapshot("g").items());
        assertTrue(warehouse.claim(player, "a"));
        assertTrue(warehouse.deletePending(player, "a"));
        assertTrue(warehouse.save("g", 1, Map.of(), transfer("b"), false));
        assertTrue(warehouse.claim(player, "b"));
        assertFalse(warehouse.deletePending(player, "a"));
        assertEquals("b", warehouse.loadPending(player).opId());
    }

    @Test void rollbackAndReceiptRemovalCommitTogether() throws Exception {
        var op = transfer("one");
        assertTrue(warehouse.save("g", 0, items, op, false));
        assertTrue(warehouse.claim(player, "one"));
        assertFalse(warehouse.save("g", 1, Map.of(), transfer("wrong"), true));
        assertEquals(items, warehouse.loadSnapshot("g").items());
        assertTrue(warehouse.save("g", 1, Map.of(), op, true));
        assertNull(warehouse.loadPending(player));
        assertTrue(warehouse.loadSnapshot("g").items().isEmpty());
    }

    private Order order(long delta) {
        return new Order(UUID.randomUUID().toString(),"fb",player,"g",
                delta == 0 ? "RENT" : delta > 0 ? "DEPOSIT" : "WITHDRAW",
                delta == 0 ? "PLAYER_POINTS" : "MONEY",100,delta);
    }

    @Test void bankCreditAndJournalCommitOnlyOnce() throws Exception {
        var o = order(90);
        assertTrue(ledger.begin(o));
        assertTrue(ledger.move(o, "CHARGING", "CHARGED"));
        PaymentLedger.Mutation credit = c -> guilds.addBank(c, "g", 90);
        assertTrue(ledger.move(o, "CHARGED", "DONE", credit));
        assertFalse(ledger.move(o, "CHARGED", "DONE", credit));
        assertFalse(ledger.move(o, "CHARGED", "REFUNDING"));
        assertEquals(90, guilds.loadGuild("g").bank());
    }

    @Test void withdrawalCanBeCompensatedOnceAfterRestart() throws Exception {
        var o = order(-100);
        assertFalse(ledger.begin(o));
        assertTrue(ledger.pending("fb", Long.MAX_VALUE, true).isEmpty());
        guilds.addBank("g",100);
        assertTrue(ledger.begin(o));
        assertEquals(0, guilds.loadGuild("g").bank());
        var restart = new PaymentLedger(db);
        assertEquals(o, restart.pending("fb", Long.MAX_VALUE, false).getFirst().order());
        assertTrue(restart.pending("zy", Long.MAX_VALUE, true).isEmpty());
        PaymentLedger.Mutation reverse = c -> guilds.addBank(c, "g", 100);
        assertTrue(restart.move(o, "PAYOUT_DUE", "REVERSED", reverse));
        assertFalse(ledger.move(o, "PAYOUT_DUE", "PAYING"));
        assertFalse(restart.move(o, "PAYOUT_DUE", "REVERSED", reverse));
        assertEquals(100, guilds.loadGuild("g").bank());
    }

    @Test void ambiguousExternalCallsAreNeverRetried() throws Exception {
        var charging = order(100);
        ledger.begin(charging);
        var paying = order(-100);
        guilds.addBank("g",100);
        ledger.begin(paying);
        assertTrue(ledger.move(paying,"PAYOUT_DUE","PAYING"));
        assertTrue(ledger.pending("fb",Long.MAX_VALUE,false).isEmpty());
        assertEquals(2, ledger.pending("fb",Long.MAX_VALUE,true).size());
    }

    @Test void failedCreditRollsBackAndRefundClaimIsExclusive() throws Exception {
        var o = order(100);
        ledger.begin(o);
        ledger.move(o,"CHARGING","CHARGED");
        assertThrows(SQLException.class, () -> ledger.move(o,"CHARGED","DONE", c -> {
            guilds.addBank(c,"g",100);
            throw new SQLException("simulated failure");
        }));
        assertEquals(0,guilds.loadGuild("g").bank());
        assertTrue(ledger.move(o,"CHARGED","REFUNDING"));
        assertFalse(ledger.move(o,"CHARGED","REFUNDING"));
        assertTrue(ledger.pending("fb",Long.MAX_VALUE,false).isEmpty());
        assertTrue(ledger.move(o,"REFUNDING","REFUND_DUE"));
        assertEquals(1,ledger.pending("fb",Long.MAX_VALUE,false).size());
        assertTrue(ledger.move(o,"REFUND_DUE","REFUNDING"));
        assertTrue(ledger.move(o,"REFUNDING","REVERSED"));
        assertTrue(ledger.pending("fb",Long.MAX_VALUE,true).isEmpty());
    }

    @Test void warehouseEntitlementAndPaymentCannotDiverge() throws Exception {
        var o = order(0);
        var settings = new WarehouseSettings();
        settings.requireRent = true;
        settings.rentPrice = new WarehouseSettings.Price(WarehouseSettings.Currency.PLAYER_POINTS,100);
        ledger.begin(o);
        ledger.move(o,"CHARGING","CHARGED");
        assertFalse(ledger.move(o,"CHARGED","DONE", c -> warehouse.purchase(c,"g",player,true,
                settings,false,1,0,42,settings.rentPrice)));
        assertEquals("CHARGED",ledger.pending("fb",Long.MAX_VALUE,false).getFirst().phase());
        assertTrue(ledger.move(o,"CHARGED","DONE", c -> warehouse.purchase(c,"g",player,true,
                settings,false,1,0,0,settings.rentPrice)));
        assertTrue(guilds.loadGuild("g").warehouseExpiresAt() > System.currentTimeMillis());
        assertFalse(ledger.move(o,"CHARGED","REFUNDING"));
    }

    @Test void formerMemberCannotWithdrawFromStaleCache() throws Exception {
        guilds.addBank("g", 100);
        guilds.deleteMember(player, "g");
        assertFalse(ledger.begin(order(-100)));
        assertEquals(100, guilds.loadGuild("g").bank());
        assertTrue(ledger.pending("fb",Long.MAX_VALUE,true).isEmpty());
    }

    @Test void pendingTransferAndCompensationSurviveDatabaseReopen() throws Exception {
        assertTrue(warehouse.save("g",0,items,transfer("persist"),false));
        var o = order(0);
        ledger.begin(o);
        assertTrue(ledger.move(o,"CHARGING","CHARGED"));
        db.shutdown();
        db.init();
        assertEquals("persist",new WarehouseRepository(db).loadPending(player).opId());
        assertEquals(o,new PaymentLedger(db).pending("fb",Long.MAX_VALUE,false).getFirst().order());
    }
}
