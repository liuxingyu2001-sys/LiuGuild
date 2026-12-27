package com.liu.liuguild.war;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工会战宠物屏蔽与 mcMMO 提示屏蔽的源码守卫（真实插件行为需服务端联调）。 */
class WarPetMcMmoGuardTest {

    private static String source(String path) throws Exception {
        return Files.readString(Path.of(path));
    }

    @Test
    void petHookBlocksSpawnUseAndRemovesExistingPets() throws Exception {
        String hook = source("src/main/java/com/liu/liuguild/hook/WarPetHook.java");
        assertTrue(hook.contains("fr.nocsy.mcpets.events.PetSpawnEvent"));
        assertTrue(hook.contains("fr.nocsy.mcpets.events.PetCastSkillEvent"));
        assertTrue(hook.contains("fr.nocsy.mcpets.events.PetOwnerInteractEvent"));
        assertTrue(hook.contains("fr.nocsy.mcpets.events.EntityMountPetEvent"));
        assertTrue(hook.contains("de.Keyle.MyPet.api.event.PetCallEvent"));
        assertTrue(hook.contains("de.Keyle.MyPet.api.event.PetActivatedEvent"));
        assertTrue(hook.contains("de.Keyle.MyPet.api.event.PetPlayerJoinEvent"));
        assertTrue(hook.contains("getActivePetsForOwner"));
        assertTrue(hook.contains("removePet"));
        assertTrue(hook.contains("getPetManager"));
        assertTrue(hook.contains("getPets"));
        assertTrue(hook.contains("PetOnHitSkillEvent"));
        assertTrue(!hook.contains("liuguild.admin"));
        assertTrue(hook.contains("enforceWarPlayers"));
        assertTrue(hook.contains("isWarRestricted"));
    }

    @Test
    void warLifecycleImmediatelyAndPeriodicallyEnforcesPetBlock() throws Exception {
        String war = source("src/main/java/com/liu/liuguild/war/WarManager.java");
        assertTrue(war.contains("plugin.warPets().enforce(player);"));
        String main = source("src/main/java/com/liu/liuguild/LiuGuild.java");
        assertTrue(main.contains("warPets.enforceWarPlayers();"));
        assertTrue(main.contains("warHookTask.cancel()"));
        assertTrue(main.contains("mcmmo.close()"));
        assertTrue(war.contains("plugin.warPets().enforce(p);"));
        assertTrue(main.contains("mcmmo.tick()"));
        assertTrue(war.contains("plugin.mcmmo().enforce(player)"));
        String season = source("src/main/java/com/liu/liuguild/war/SeasonService.java");
        int start = season.indexOf("capturing.add(entry.player())");
        String beforeSnapshot = season.substring(start, season.indexOf("plugin.kits().snapshot(player)", start));
        assertTrue(beforeSnapshot.contains("plugin.warPets().enforce(player)"));
        assertTrue(beforeSnapshot.contains("plugin.mcmmo().enforce(player)"));
    }

    @Test
    void mcMmoNotificationEventIsCancelledForRestrictedPlayers() throws Exception {
        String hook = source("src/main/java/com/liu/liuguild/hook/McMmoHook.java");
        assertTrue(hook.contains("com.gmail.nossr50.events.skills.McMMOPlayerNotificationEvent"));
        assertTrue(hook.contains("suppressNotification"));
        assertTrue(hook.contains("SubSkillEvent"));
        assertTrue(hook.contains("McMMOPlayerPreXpGainEvent"));
        assertTrue(hook.contains("resetAbilityMode"));
        assertTrue(hook.contains("getPermissionNodeAddress"));
        assertTrue(hook.contains("mask.remove()"));
        assertTrue(hook.contains("isWarRestricted"));
    }

    @Test
    void configAndSoftDependDeclarePetAndNotificationHooks() throws Exception {
        String config = source("src/main/resources/config.yml");
        assertTrue(config.contains("block-in-war: true"));
        // mcMMO 只有一个开关，不再保留技能/提示/经验的拆分键。
        assertTrue(!config.contains("suppress-abilities-in-war"));
        assertTrue(!config.contains("suppress-notifications-in-war"));
        assertTrue(!config.contains("suppress-xp-in-war"));
        String plugin = source("src/main/resources/plugin.yml");
        assertTrue(plugin.contains("- LiuPets"));
        assertTrue(plugin.contains("- MCPets"));
        assertTrue(plugin.contains("- MyPet"));
    }
}
