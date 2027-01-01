package com.liu.liuguild.war;

import com.liu.liuguild.LiuGuild;
import com.liu.liuguild.config.Settings;
import com.liu.liuguild.config.WarSettings;
import com.liu.liuguild.db.Database;
import com.liu.liuguild.db.DbConfig;
import org.bukkit.Server;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真正的 SQLite 结算、认领和回写，主线程调度与外部插件命令使用替身。 */
class SeasonPrizeDeliveryTest {
    private static final List<String> COMMANDS = List.of(
            "lp user {player} permission set customcrops.giant_harvest.use true",
            "ce item give {player} customcrops:giant_harvest_shears 1",
            "ce item give {player} jiu:core 1");
    private final UUID id = UUID.randomUUID();
    private final LiuGuild plugin = mock(LiuGuild.class);
    private final Server server = mock(Server.class);
    private final ConsoleCommandSender console = mock(ConsoleCommandSender.class);
    private final PluginManager plugins = mock(PluginManager.class);
    private final Player player = mock(Player.class);
    private final PlayerInventory inventory = mock(PlayerInventory.class);
    private final WarManager war = mock(WarManager.class);
    private final Deque<Runnable> scheduled = new ArrayDeque<>();
    private Database db;
    private SeasonRepository repo;
    private SeasonPrizeDelivery delivery;

    @BeforeEach void setup(@TempDir Path temp) throws Exception {
        var config = new DbConfig();
        config.type = "sqlite";
        config.sqliteFile = temp.resolve("prizes.db").toString();
        db = new Database(config, Logger.getLogger("PrizeTest"));
        db.init();
        repo = new SeasonRepository(db);
        repo.init();
        repo.create(new SeasonRepository.Event("event", "season", "zy", "REGISTERING", Long.MAX_VALUE, 1));
        repo.enter(new SeasonRepository.Entry("event", id, "team", "fb", "world", 1, 2, 3, 0, 0, "ADMITTED"));
        repo.finish("event", List.of(new SeasonBattle.Standing("team", 1, 4, 0, 1)), Map.of(), false,
                Map.of(id, String.join("\n", COMMANDS)));
        repo.entryState("event", id, "RETURNED");
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(plugin.getServer()).thenReturn(server);
        when(server.getConsoleSender()).thenReturn(console);
        when(server.getPluginManager()).thenReturn(plugins);
        when(plugins.isPluginEnabled(anyString())).thenReturn(true);
        doReturn(List.of(player)).when(server).getOnlinePlayers();
        when(plugin.settings()).thenReturn(new Settings(null,null,new WarSettings(),null,null,null,null,null,null));
        when(plugin.player(id)).thenReturn(player);
        when(plugin.seasons()).thenReturn(mock(SeasonService.class));
        when(plugin.war()).thenReturn(war);
        when(war.readyForRally(id)).thenReturn(true);
        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("Winner");
        when(player.isOnline()).thenReturn(true);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getStorageContents()).thenReturn(new ItemStack[2]);
        when(server.dispatchCommand(eq(console), anyString())).thenReturn(true);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(plugin).sync(any());
        doAnswer(call -> { scheduled.add(call.getArgument(0)); return null; }).when(plugin).syncDelayed(any(), anyLong());
        delivery = new SeasonPrizeDelivery(plugin, repo, Runnable::run);
    }

    @AfterEach void close() { if (db != null) db.shutdown(); }

    @Test void waitsForInventoryAndSyncThenDispatchesOnceInOrder() throws Exception {
        when(inventory.getStorageContents()).thenReturn(new ItemStack[1]);
        delivery.tick(0);
        assertTrue(scheduled.isEmpty());
        when(inventory.getStorageContents()).thenReturn(new ItemStack[2]);
        when(war.readyForRally(id)).thenReturn(false);
        delivery.tick(5000);
        assertTrue(scheduled.isEmpty());
        when(war.readyForRally(id)).thenReturn(true);
        when(plugins.isPluginEnabled("LuckPerms")).thenReturn(false);
        delivery.tick(10000);
        assertTrue(scheduled.isEmpty());
        when(plugins.isPluginEnabled("LuckPerms")).thenReturn(true);
        delivery.tick(15000);
        scheduled.remove().run();
        var order = inOrder(server);
        for (String command : COMMANDS) order.verify(server).dispatchCommand(console, command.replace("{player}", "Winner"));
        delivery.tick(20000);
        assertTrue(scheduled.isEmpty());
        assertTrue(repo.readyPrizes(List.of(id)).isEmpty());
    }

    @Test void disconnectAndOrderlyShutdownReleaseOnlyUnstartedPrizes() throws Exception {
        delivery.tick(0);
        when(player.isOnline()).thenReturn(false);
        scheduled.remove().run();
        assertEquals(1, repo.readyPrizes(List.of(id)).size());
        when(player.isOnline()).thenReturn(true);
        delivery.tick(5000);
        assertTrue(repo.readyPrizes(List.of(id)).isEmpty());
        delivery.close();
        scheduled.remove().run();
        verify(server, never()).dispatchCommand(any(), anyString());
        assertEquals(1, new SeasonRepository(db).readyPrizes(List.of(id)).size());
    }

    @Test void failureCheckingPlayerAfterClaimKeepsThePrize() throws Exception {
        delivery.tick(0);
        when(war.readyForRally(id)).thenThrow(new IllegalStateException("dependency not ready"));
        scheduled.remove().run();
        verify(server, never()).dispatchCommand(any(), anyString());
        assertEquals(1, repo.readyPrizes(List.of(id)).size());
    }

    @Test void partialFailureDoesNotRepeatPermanentPermissionOrItems() throws Exception {
        when(server.dispatchCommand(eq(console), anyString())).thenReturn(true, false).thenThrow(new IllegalStateException());
        delivery.tick(0);
        scheduled.remove().run();
        delivery.tick(5000);
        assertTrue(scheduled.isEmpty());
        verify(server, times(3)).dispatchCommand(eq(console), anyString());
        try (var c = db.source().getConnection(); var st = c.createStatement();
             var row = st.executeQuery("SELECT state,failed_lines FROM " + db.t("season_commands"))) {
            assertTrue(row.next());
            assertEquals("REVIEW", row.getString(1));
            assertEquals("[2, 3]", row.getString(2));
        }
    }
}
