package com.liu.liuguild.crossserver;

import com.liu.liuguild.config.MainSettings;
import com.liu.liuguild.crossserver.CrossServerBus.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** 仅连接显式指定的本地测试端口。所有键都使用独立前缀和过期时间。 */
@EnabledIfSystemProperty(named = "test.redis.port", matches = "[0-9]+")
class TransferTicketRedisTest {
    @Test
    void onlyDestinationCanConsumeOnceAndOldTimeoutCannotCancelRetry() throws Exception {
        var config = new MainSettings();
        config.redisChannel = "ticket-test-" + UUID.randomUUID();
        config.serverId = "wrong";
        config.redisPort = Integer.parseInt(System.getProperty("test.redis.port"));
        var bridge = new RedisBridge(null, config);
        assertTrue(bridge.connect(), bridge.lastError());
        try {
            var bus = new CrossServerBus(null, config, bridge, null);
            var id = UUID.randomUUID();
            var first = CrossServerBus.ticket("HOST", "war");
            var second = CrossServerBus.ticket("HOST", "war");
            assertTrue(bus.writeTicket(Route.WAR, id, first));
            assertTrue(bus.setPendingWars(Map.of(id, second)));
            bus.cancelTicket(Route.WAR, id, first);
            assertTrue(bus.writeTicket(Route.RETURN, id, CrossServerBus.ticket("home","return")));
            assertArrayEquals(new String[4], bus.consumePendingMarkers(id));
            config.serverId = "host";
            try (var pool = Executors.newFixedThreadPool(2)) {
                Callable<String[]> take = () -> bus.consumePendingMarkers(id);
                int hits = 0;
                for (var task : pool.invokeAll(List.of(take, take))) {
                    String[] values = task.get();
                    assertEquals(4, values.length, bridge.lastError());
                    if ("war".equals(values[0])) hits++;
                    assertNull(values[1]);
                }
                assertEquals(1, hits);
            }
            config.serverId = "home";
            assertArrayEquals(new String[]{null,"return",null,null}, bus.consumePendingMarkers(id));
            assertTrue(bus.writeTicket(Route.ARENA, id, CrossServerBus.ticket("home","arena")));
            assertTrue(bus.writeTicket(Route.SPECTATE, id, CrossServerBus.ticket("home","spectate")));
            assertArrayEquals(new String[]{null,null,"arena","spectate"}, bus.consumePendingMarkers(id));
            assertTrue(bus.markWarReconnect(id, "new", 10));
            bus.clearWarReconnect(id, "old");
            assertNull(bus.consumeWarReconnect(id, "old"));
            assertEquals("new", bus.consumeWarReconnect(id, "new"));
            assertNull(bus.consumeWarReconnect(id, "new"));
        } finally {
            bridge.close();
        }
    }
}
