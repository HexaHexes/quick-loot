package org.bitwisemadness.quickloot;

import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.bitwisemadness.quickloot.compat.DragonMineZIntegration;
import org.bitwisemadness.quickloot.config.QuickLootConfig;
import org.bitwisemadness.quickloot.net.Payloads;
import org.bitwisemadness.quickloot.party.BetterPartyAdapter;
import org.bitwisemadness.quickloot.party.FtbTeamsAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Quick: Loot! inserts mob and block drops straight into the player's
 * inventory, with optional Sophisticated Backpacks overflow, Loot Journal
 * notifications, and party loot distribution.
 *
 * <p>Forge events and payloads everywhere, with one narrowly-scoped mixin
 * (issue #29): DragonMine Z's ki terrain destruction fires no Forge event at
 * all, so its seam is a mixin config registered from here only when that mod
 * is loaded.</p>
 */
@Mod(QuickLoot.MOD_ID)
public final class QuickLoot {

    public static final String MOD_ID = "quick_loot";
    public static final Logger LOGGER = LoggerFactory.getLogger("Quick: Loot!");

    public QuickLoot(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.SERVER, QuickLootConfig.SERVER_SPEC);
        // Forge has no RegisterPayloadHandlersEvent: the channel exists from
        // construction on, which is also when the handshake starts advertising
        // it (issue #114).
        Payloads.register();
        if (ModList.get().isLoaded("better_party")) {
            // Both physical sides: Better Party validates settings writes
            // against its registry, and the client encodes requests with the
            // same definitions (issue #21).
            BetterPartyAdapter.registerAddonSettings();
        }
        if (ModList.get().isLoaded("ftbteams")) {
            // Before any team collects its property set (team creation and
            // world load both happen after all mod constructors) (issue #21).
            FtbTeamsAdapter.registerTeamProperties();
        }
        if (ModList.get().isLoaded("dragonminez")) {
            // DMZ has no block-drop gamerule of its own, so quick-loot owns
            // doKiBlastDrops - constructor-time, before any world builds its
            // GameRules map, and only on launches that carry DMZ (issue #59).
            DragonMineZIntegration.registerGameRule();
        }
        LOGGER.info("Quick: Loot! initialized");
    }
}
