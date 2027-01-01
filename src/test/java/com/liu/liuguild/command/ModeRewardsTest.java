package com.liu.liuguild.command;

import com.liu.liuguild.config.WarMode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModeRewardsTest {
    @Test void meleeShowsRanksAndCountsWithoutDisclosingCommands() {
        WarMode mode = new WarMode();
        mode.melee = true;
        mode.rankRewards = Map.of(2, 18000L, 1, 30000L);
        mode.rankCommands = Map.of(1, List.of("hidden", "hidden"), 3, List.of("hidden"));
        var lines = GuildAdminCommand.modeRewards(mode);
        assertEquals(4, lines.size());
        assertTrue(lines.get(1).contains("30000") && lines.get(1).contains("2 条"));
        assertTrue(lines.get(2).contains("18000") && lines.get(2).contains("0 条"));
        assertTrue(lines.get(3).contains("#3") && lines.get(3).contains("1 条"));
        assertFalse(lines.toString().contains("hidden"));
        assertFalse(lines.toString().contains("胜个人金币"));
    }

    @Test void matchShowsAmountsAndItsDailyLimit() {
        WarMode mode = new WarMode();
        var lines = GuildAdminCommand.modeRewards(mode);
        assertTrue(lines.getFirst().contains("3000") && lines.getFirst().contains("600"));
        assertTrue(lines.getLast().contains("12000"));
        mode.dailyGuildFundsCap = 0;
        assertTrue(GuildAdminCommand.modeRewards(mode).getLast().contains("不限"));
    }
}
