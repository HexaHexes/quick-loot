package org.bitwisemadness.quickloot.config;

import net.minecraftforge.common.ForgeConfigSpec;
import org.bitwisemadness.quickloot.party.PartyAmount;
import org.bitwisemadness.quickloot.party.PartyRule;
import org.bitwisemadness.quickloot.party.PartySource;

/**
 * The server config spec.
 *
 * <p>Every default keeps install-with-defaults behaviour equivalent to vanilla
 * plus straight insertion: party sharing inert (killing-blow + owner-only).</p>
 */
public final class QuickLootConfig {

    public static final Server SERVER;
    public static final ForgeConfigSpec SERVER_SPEC;

    static {
        ForgeConfigSpec.Builder serverBuilder = new ForgeConfigSpec.Builder();
        SERVER = new Server(serverBuilder);
        SERVER_SPEC = serverBuilder.build();
    }

    private QuickLootConfig() {
    }

    /** SERVER: gameplay-authoritative values; clients cannot influence them. */
    public static final class Server {

        public final ForgeConfigSpec.BooleanValue enabled;
        public final ForgeConfigSpec.BooleanValue mobDrops;
        public final ForgeConfigSpec.BooleanValue blockDrops;
        public final ForgeConfigSpec.BooleanValue mobExperience;
        public final ForgeConfigSpec.BooleanValue blockExperience;
        public final ForgeConfigSpec.BooleanValue kiBlocks;
        public final ForgeConfigSpec.IntValue kiBlocksMaxDrops;
        public final ForgeConfigSpec.BooleanValue lightmansCoins;
        public final ForgeConfigSpec.BooleanValue corpseHarvest;
        public final ForgeConfigSpec.BooleanValue useBackpacks;
        public final ForgeConfigSpec.BooleanValue coinsToWallet;
        public final ForgeConfigSpec.BooleanValue lootJournalNotify;
        public final ForgeConfigSpec.BooleanValue partyEnabled;
        public final ForgeConfigSpec.EnumValue<PartySource> partySource;
        public final ForgeConfigSpec.EnumValue<PartyRule> partyLootRule;
        public final ForgeConfigSpec.EnumValue<PartyAmount> partyLootAmount;

        private Server(ForgeConfigSpec.Builder builder) {
            builder.push("drops");
            enabled = builder.comment(
                    "Master switch for all Quick: Loot! behaviour.")
                    .define("enabled", true);
            mobDrops = builder.comment(
                    "Insert mob death drops into the killing player's inventory instead of spawning them.")
                    .define("mobDrops", true);
            blockDrops = builder.comment(
                    "Insert block break drops into the breaking player's inventory instead of spawning them.")
                    .define("blockDrops", true);
            mobExperience = builder.comment(
                    "Award mob kill experience directly to the recipients instead of spawning orbs. Independent of mobDrops: either key can be on without the other.")
                    .define("mobExperience", true);
            blockExperience = builder.comment(
                    "Award block break experience directly to the breaker instead of spawning orbs. Independent of blockDrops: either key can be on without the other.")
                    .define("blockExperience", true);
            kiBlocks = builder.comment(
                    "Let DragonMine Z ki attacks produce block drops at all (requires DragonMine Z). The drops ride blockDrops straight into the attacking player's inventory, and blockExperience its experience; with this off ki terrain destruction keeps its native drop-less behaviour entirely.")
                    .define("kiBlocks", true);
            kiBlocksMaxDrops = builder.comment(
                    "How many blocks a single ki attack may produce drops for, so one blast cannot flood the world with item entities. Blocks beyond the cap are still destroyed, natively without drops.")
                    .defineInRange("kiBlocksMaxDrops", 2048, 0, Integer.MAX_VALUE);
            lightmansCoins = builder.comment(
                    "Collect Lightman's Currency coins spawned at a mob's death into the insert pipeline (requires Lightman's Currency; also needs drops.enabled and drops.mobDrops). With this off the coins stay on the ground like any other drop.")
                    .define("lightmansCoins", true);
            corpseHarvest = builder.comment(
                    "Insert items spawned during a right-click corpse harvest (Ice and Fire dragon remains, and other corpses whose harvest drops spawn on the spot) into the harvester's inventory (also needs drops.enabled and drops.mobDrops). With this off the harvest drops stay on the ground.")
                    .define("corpseHarvest", true);
            useBackpacks = builder.comment(
                    "Run inserted loot through the pickup-response chain of carried Sophisticated Backpacks before the inventory: a Pickup, Advanced Pickup, Magnet or Advanced Magnet upgrade decides what its backpack claims (its filter and settings apply), a backpack without one of those upgrades receives nothing, and with this off backpacks are not consulted at all.")
                    .define("useBackpacks", true);
            coinsToWallet = builder.comment(
                    "Route Lightman's Currency coin stacks into the player's equipped wallet before inventory insertion (requires Lightman's Currency; inventory and backpacks remain the fallback when no wallet is equipped or the wallet cannot take the coins).")
                    .define("coinsToWallet", true);
            lootJournalNotify = builder.comment(
                    "Send inserted stacks and directly-awarded experience to the client so Loot Journal shows pickup notifications (requires Loot Journal on the client).")
                    .define("lootJournalNotify", true);
            builder.pop();

            builder.push("party");
            partyEnabled = builder.comment(
                    "Distribute mob loot among party members. With lootRule = KILLING_BLOW the behaviour is identical to solo play.")
                    .define("enabled", true);
            partySource = builder.comment(
                    "Which party mod supplies membership. AUTO tries Better Party, then Open Parties and Claims, then FTB Teams.")
                    .defineEnum("source", PartySource.AUTO);
            partyLootRule = builder.comment(
                    "Who receives loot: KILLING_BLOW = the killer only; ROUND_ROBIN = one rotating member per kill; FREE_FOR_ALL = every eligible member.")
                    .defineEnum("lootRule", PartyRule.KILLING_BLOW);
            partyLootAmount = builder.comment(
                    "How much each recipient gets: OWNER_ONLY = the primary recipient only; FULL_TO_ALL = a full copy per recipient (duplicates by design); SPLIT_EQUALLY = divide stacks, remainders to the primary first.")
                    .defineEnum("lootAmount", PartyAmount.OWNER_ONLY);
            builder.pop();
        }
    }
}
