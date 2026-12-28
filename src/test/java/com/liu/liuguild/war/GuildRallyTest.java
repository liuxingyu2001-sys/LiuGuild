package com.liu.liuguild.war;

import com.liu.liuguild.config.WarSettings;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GuildRallyTest {
    private static SeasonRepository.Entry entry(int n, String guild, String state) {
        return new SeasonRepository.Entry("round", new UUID(0, n), guild, "99",
                "world", 1, 2, 3, 0, 0, state);
    }

    @Test void useOriginalTeamOrderWithoutReclaimingVacatedSeats() {
        var first = entry(1, "A", "ADMITTED");
        var second = entry(2, "A", "REGISTERED");
        var third = entry(3, "A", "REGISTERED");
        var solo = entry(4, "B", "REGISTERED");
        assertEquals(Set.of(second.player()), GuildRally.qualified(List.of(third, solo, second, first), 2, 2));
        assertEquals("99", second.source());
    }

    @Test void neverRecallLeftOrReturnedPlayers() {
        var roster = List.of(entry(1, "A", "LEFT"), entry(2, "A", "RETURNED"));
        assertTrue(GuildRally.qualified(roster, 1, 10).isEmpty());
    }

    @Test void combineConcurrentEventsAndBlockConflictingPlayer() {
        var a = GuildRally.ticket("match:1", new UUID(0, 1), true);
        var b = GuildRally.ticket("season:1", new UUID(0, 2), true);
        var conflict = GuildRally.ticket("season:1", a.player(), true);
        assertEquals(List.of(a, b), GuildRally.merge(List.of(a, a, b)));
        assertEquals(List.of(b), GuildRally.merge(List.of(a, conflict, b)));
        assertEquals(a.token(), GuildRally.ticket("match:1", a.player(), false).token());
        assertNotEquals(a.token(), conflict.token());
    }

    @Test void launchKeepsTheReservation() {
        UUID id = UUID.randomUUID();
        var waiting = GuildRally.ticket("match:1", id, false);
        var go = GuildRally.ticket("match:1", id, true);
        assertTrue(go.launch());
        assertFalse(waiting.launch());
        assertEquals(waiting.token(), go.token());
        assertTrue(GuildRally.merge(List.of(waiting,go)).isEmpty());
    }

    @Test void independentSwitch() {
        YamlConfiguration config = new YamlConfiguration();
        assertTrue(WarSettings.parse(config).rallyEnabled);
        config.set("war.rally-enabled", false);
        assertFalse(WarSettings.parse(config).rallyEnabled);
    }
}
