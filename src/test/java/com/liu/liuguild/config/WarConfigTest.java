package com.liu.liuguild.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工会战配置解析的边界（默认模式大小写、时间表清洗、赛季倍率下限）。 */
class WarConfigTest {
    @Test
    void seasonCommandsFromBundledModes() throws Exception {
        String yaml = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/war-modes.yml"));
        var global = war(java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/war.yml")));
        var settings = modes(yaml, global);
        assertEquals(15, global.matchAcceptSeconds);
        assertEquals(3, global.fastStartMinPrepareSeconds);
        var match = settings.mode("match");
        assertEquals(3000L, match.winGuildFunds);
        assertEquals(600L, match.loseGuildFunds);
        assertEquals(4 * match.winGuildFunds, match.dailyGuildFundsCap);
        assertEquals(30, settings.mode("season").seasonRegistrationSeconds);
        assertEquals(java.util.Map.of(1, 30000L, 2, 18000L, 3, 10000L), settings.mode("season").rankRewards);
        var commands = settings.mode("season").copy().rankCommands;
        assertEquals(List.of("lp user {player} permission set customcrops.giant_harvest.use true",
                "ce item give {player} customcrops:giant_harvest_shears 1",
                "ce item give {player} jiu:core 1"), commands.get(1));
        assertEquals(List.of("ce item give {player} jiu:core 1"), commands.get(2));
        assertEquals(List.of("ce item give {player} jiu:jiu 3"), commands.get(3));
        assertEquals(3, commands.size());
        assertTrue(settings.mode("match").rankCommands.isEmpty());
    }

    @Test
    void rankCommandsIgnoreInvalidLinesAndCanBeCleared() throws Exception {
        WarSettings base = war("""
                war:
                  defaults:
                    season:
                      rank-commands:
                        '1': ['/give {player} diamond 1', '# skip', '', '/', "first\\nsecond"]
                        '0': ['bad']
                        invalid: ['bad']
                """);
        var settings = modes("""
                modes:
                  season:
                    season:
                      rank-commands: {}
                  custom:
                    season:
                      melee: true
                """, base);
        assertTrue(settings.mode("season").rankCommands.isEmpty());
        assertEquals(java.util.Map.of(1, List.of("give {player} diamond 1")), settings.mode("custom").rankCommands);
    }

    private static WarSettings war(String yaml) throws Exception {
        YamlConfiguration c = new YamlConfiguration();
        c.loadFromString(yaml);
        return WarSettings.parse(c);
    }

    private static WarModeSettings modes(String yaml, WarSettings war) throws Exception {
        YamlConfiguration c = new YamlConfiguration();
        c.loadFromString(yaml);
        return WarModeSettings.parse(c, war);
    }

    @Test
    void defaultModeIsCaseInsensitive() throws Exception {
        WarSettings w = war("war:\n  default-mode: Season\n");
        WarModeSettings m = modes("modes:\n  season:\n    display: 赛季\n  match: {}\n", w);
        assertEquals("season", m.defaultMode);
        assertEquals("赛季", m.mode("season").display);
    }

    @Test
    void unknownDefaultModeFallsBackToARegisteredMode() throws Exception {
        WarSettings w = war("war:\n  default-mode: nope\n");
        WarModeSettings m = modes("modes:\n  season: {}\n  match: {}\n", w);
        assertTrue(m.modes.containsKey(m.defaultMode));
    }

    @Test
    void blankScheduleEntriesAreDropped() throws Exception {
        WarSettings w = war("");
        WarModeSettings m = modes("modes:\n  season:\n    schedule: [' ', 'sat 20:00', '']\n", w);
        assertEquals(List.of("sat 20:00"), m.mode("season").schedule);
    }

    @Test
    void modesCanOverrideEquipmentAndHealthIndependently() throws Exception {
        WarSettings w = war("war:\n  defaults:\n    fair-equipment: true\n    fair-health: true\n");
        WarModeSettings m = modes("""
                modes:
                  match:
                    fair-equipment: true
                    fair-health: true
                  owngear:
                    fair-equipment: false
                    fair-health: false
                """, w);
        assertTrue(m.mode("match").fairEquipment);
        assertFalse(m.mode("owngear").fairEquipment);
        assertFalse(m.mode("owngear").fairHealth);
    }

    @Test
    void fairBaseHealthInheritsAndCanBeOverriddenPerMode() throws Exception {
        WarSettings w = war("war:\n  defaults:\n    fair-health: true\n    fair-base-health: 20\n");
        WarMode inherited = modes("modes:\n  match: {}\n", w).mode("match");
        assertTrue(inherited.fairHealth);
        assertEquals(20.0, inherited.fairBaseHealth, 1.0E-9);

        WarMode overridden = modes("modes:\n  match:\n    fair-base-health: 30\n", w).mode("match");
        assertEquals(30.0, overridden.fairBaseHealth, 1.0E-9);

        // 非法值钳到 1..1024，避免把玩家血量压到 0 或无限大
        WarMode low = modes("modes:\n  match:\n    fair-base-health: 0\n", w).mode("match");
        assertEquals(1.0, low.fairBaseHealth, 1.0E-9);
        WarMode high = modes("modes:\n  match:\n    fair-base-health: 99999\n", w).mode("match");
        assertEquals(1024.0, high.fairBaseHealth, 1.0E-9);
    }

    @Test
    void modeRulesCanLiveDirectlyBesideDefaultsInWarYml() throws Exception {
        WarSettings w = war("""
                war:
                  defaults:
                    fair-equipment: true
                    team-size: 8
                  match:
                    arena: main
                  owngear:
                    fair-equipment: false
                    fair-health: false
                """);
        WarModeSettings m = modes("modes:\n  match:\n    duration-seconds: 120\n", w);
        assertEquals(8, m.mode("owngear").teamSize);
        assertFalse(m.mode("owngear").fairEquipment);
        assertFalse(m.mode("owngear").fairHealth);
        assertEquals("main", m.mode("match").arena);
        assertEquals(120, m.mode("match").durationSeconds);
        assertFalse(w.inlineModes.containsKey("defaults"));
        assertFalse(w.inlineModes.containsKey("score"));
    }

    @Test
    void warModesSectionAndDirectModeShareTheSameLayer() throws Exception {
        WarSettings w = war("""
                war:
                  owngear:
                    fair-equipment: false
                  modes:
                    owngear:
                      fair-health: false
                """);
        WarModeSettings m = modes("", w);
        assertFalse(m.mode("owngear").fairEquipment);
        assertFalse(m.mode("owngear").fairHealth);
    }

    @Test
    void warModesFileWinsOverWarYmlInlineRules() throws Exception {
        WarSettings w = war("war:\n  owngear:\n    fair-equipment: false\n");
        WarModeSettings m = modes("modes:\n  owngear:\n    fair-equipment: true\n", w);
        assertTrue(m.mode("owngear").fairEquipment);
    }

    @Test
    void meleeAndRankRewardsParseFromWarYmlOrModeFile() throws Exception {
        WarSettings w = war("""
                war:
                  custom-melee:
                    season:
                      melee: true
                      rank-rewards:
                        '1': 7000
                        '2': 4000
                """);
        WarModeSettings m = modes("", w);
        WarMode melee = m.mode("custom-melee");
        assertTrue(melee.melee);
        assertEquals(7000L, melee.rankRewards.get(1));
        assertEquals(4000L, melee.rankRewards.get(2));
        assertFalse(m.mode("custom-melee").rankRewards.containsKey(3));
    }

    @Test
    void seasonIsMeleeAndUsesDefaultRankRewardsWhenNotConfigured() throws Exception {
        WarSettings w = war("");
        WarMode season = modes("modes:\n  season: {}\n", w).mode("season");
        assertTrue(season.melee);
        assertEquals(30000L, season.rankRewards.get(1));
        assertEquals(10000L, season.rankRewards.get(3));
        assertFalse(modes("modes:\n  match: {}\n", w).mode("match").melee);
    }

    @Test
    void meleeRegistrationWindowIsConfigurableAndClamped() throws Exception {
        WarSettings w = war("");
        WarModeSettings m = modes("modes:\n  season:\n    season:\n      registration-seconds: 2\n", w);
        assertEquals(5, m.mode("season").seasonRegistrationSeconds);
        WarModeSettings m2 = modes("modes:\n  season:\n    season:\n      registration-seconds: 45\n", w);
        assertEquals(45, m2.mode("season").seasonRegistrationSeconds);
    }

    @Test
    void extraRewardsInheritUnlessModeExplicitlyOverrides() throws Exception {
        WarSettings w = war("""
                war:
                  defaults:
                    rewards:
                      extra:
                        - name: 默认奖励
                          commands: ["say {player}"]
                """);
        WarModeSettings inherited = modes("modes:\n  match: {}\n", w);
        assertEquals(1, inherited.mode("match").extraRewards.size());
        WarModeSettings cleared = modes("modes:\n  match:\n    rewards:\n      extra: []\n", w);
        assertTrue(cleared.mode("match").extraRewards.isEmpty());
    }

    @Test
    void globalBroadcastQueueAppliesUnlessModeOverridesIt() throws Exception {
        WarSettings w = war("war:\n  broadcast-queue: false\n");
        WarModeSettings m = modes("modes:\n  match: {}\n  season:\n    broadcast-queue: true\n", w);
        assertFalse(m.mode("match").broadcastQueue);
        assertTrue(m.mode("season").broadcastQueue);
    }

    @Test
    void seasonMultiplierNeverDropsBelowOne() throws Exception {
        WarSettings w = war("");
        WarModeSettings m = modes("modes:\n  season:\n    season:\n      points-multiplier: 0.25\n", w);
        assertEquals(1.0, m.mode("season").seasonPointsMultiplier);
    }

    @Test
    void parsesKothObjective() throws Exception {
        WarSettings w = war("");
        WarModeSettings m = modes("""
                modes:
                  koth:
                    objective:
                      type: KOTH
                      points-per-second: 2
                      target: 50
                      name: 中心
                """, w);
        WarMode mode = m.mode("koth");
        assertEquals("koth", mode.objectiveType);
        assertEquals(2, mode.objectivePointsPerSecond);
        assertEquals(50, mode.objectiveTarget);
        assertEquals("中心", mode.objectiveName);
    }

    @Test
    void parsesArenaPool() throws Exception {
        WarSettings w = war("");
        WarModeSettings m = modes("""
                modes:
                  match:
                    arena: main
                    arenas: [main, arena2, arena2]
                """, w);
        assertEquals(java.util.List.of("main", "arena2"), m.mode("match").arenaPool);
        assertTrue(modes("modes:\n  match: {}\n", w).mode("match").arenaPool.isEmpty());
    }

    @Test
    void parsesNameplateSettings() throws Exception {
        WarSettings w = war("""
                war:
                  nameplate:
                    enabled: false
                    format-a: "A:{guild}:{player}"
                    format-b: "B:{guild}"
                """);
        assertFalse(w.nameplateEnabled);
        assertEquals("A:{guild}:{player}", w.nameplateFormatA);
        assertEquals("B:{guild}", w.nameplateFormatB);
    }

    @Test
    void nameplateSectionIsNotParsedAsAWarMode() throws Exception {
        WarSettings w = war("""
                war:
                  nameplate:
                    enabled: true
                    format-a: "A:{guild}"
                    format-b: "B:{guild}"
                  defaults:
                    team-size: 8
                """);
        assertFalse(w.inlineModes.containsKey("nameplate"),
                "nameplate 是全局配置段，不能出现在工会战模式列表里");
        assertEquals(8, w.defaults.teamSize);
    }

    @Test
    void parsesMultiGuildMatchWindows() throws Exception {
        WarSettings w = war("""
                war:
                  match-gather-seconds: 12
                  match-accept-seconds: 8
                """);
        assertEquals(12, w.matchGatherSeconds);
        assertEquals(8, w.matchAcceptSeconds);
    }
}
