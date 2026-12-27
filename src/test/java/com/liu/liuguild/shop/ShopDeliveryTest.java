package com.liu.liuguild.shop;

import com.liu.liuguild.db.Database;
import com.liu.liuguild.db.DbConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ShopDeliveryTest {
    @Test void deliveredSnapshotCannotAuthorizeAnotherDelivery(@TempDir Path temp) throws Exception {
        DbConfig config = new DbConfig();
        config.type = "sqlite";
        config.sqliteFile = temp.resolve("delivery.db").toString();
        Database db = new Database(config, Logger.getLogger("Delivery"));
        db.init();
        try {
            ShopRepository shop = new ShopRepository(db);
            UUID player = UUID.randomUUID();
            for (String id : new String[]{"sold", "refund"}) {
                shop.savePending(new ShopRepository.Pending(id, player, "g", "ADD", null,
                        "item", 1, "TO_REMOVE", "before", "after"));
            }
            assertTrue(shop.markPendingState("sold", "DONE"));
            assertFalse(shop.claimListingRefund("sold"));
            assertTrue(shop.claimListingRefund("refund"));
            assertFalse(shop.markPendingState("refund", "DONE"));
            assertFalse(shop.claimListingRefund("refund"));
            shop.deletePending("sold");
            shop.deletePending("refund");
            for (String action : new String[]{"BUY", "REMOVE"}) {
                shop.savePending(new ShopRepository.Pending(action, player, "g", action, "listing",
                        "item", 1, "READY", "sameSnapshot", null));
                assertFalse(shop.discardPrepared(action));
                assertTrue(shop.claimDelivery(action));
                assertFalse(shop.claimDelivery(action));
                assertTrue(shop.releaseUndelivered(action));
                assertFalse(shop.releaseUndelivered(action));
                assertTrue(shop.claimDelivery(action));
                assertFalse(new ShopRepository(db).claimDelivery(action));
                assertFalse(shop.discardPrepared(action));
                assertEquals("DELIVERING", shop.loadPending(player).getFirst().state());
                shop.deletePending(action);
            }
        } finally { db.shutdown(); }
    }

    @Test void uncertainDeliveryNeverCallsGive() throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/liu/liuguild/shop/ShopService.java"));
        int from = source.indexOf("else if (\"DELIVERING\".equals(pending.state()))");
        String recovery = source.substring(from,source.indexOf("未知商店交接状态",from));
        assertFalse(recovery.contains("give("));
        assertTrue(recovery.contains("shop-delivery-review"));
    }

    @Test void currencyHelpIsConsistent() throws Exception {
        String config = Files.readString(Path.of("src/main/resources/guild.yml"));
        assertTrue(config.contains("扣买家个人工会资金，税后收入进工会公共资金"));
        assertFalse(config.contains("Vault 收入进工会金币银行"));
        String messages = Files.readString(Path.of("src/main/resources/messages.yml"));
        assertFalse(messages.contains("shop-prompt-buy-price:"));
        assertFalse(messages.contains("shop-listed-buy:"));
    }
}
