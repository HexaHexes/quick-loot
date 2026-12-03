package org.bitwisemadness.quickloot.gametest;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.betterparty.api.v1.settings.BetterPartyAddonSettings;
import dev.ftb.mods.ftblibrary.icon.Color4I;
import dev.ftb.mods.ftbteams.api.FTBTeamsAPI;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.living.LivingExperienceDropEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.network.connection.ConnectionType;
import org.bitwisemadness.quickloot.QuickLoot;
import org.bitwisemadness.quickloot.config.QuickLootConfig;
import org.bitwisemadness.quickloot.loot.DropEvents;
import org.bitwisemadness.quickloot.net.InsertedPayload;
import org.bitwisemadness.quickloot.party.BetterPartyAdapter;
import org.bitwisemadness.quickloot.party.FtbTeamsAdapter;
import org.bitwisemadness.quickloot.party.PartyAmount;
import org.bitwisemadness.quickloot.party.PartyBridge;
import org.bitwisemadness.quickloot.party.PartyBridgeRegistry;
import org.bitwisemadness.quickloot.party.PartyRule;
import org.bitwisemadness.quickloot.party.PartySettingOverrides;
import org.bitwisemadness.quickloot.party.PartySource;
import org.bitwisemadness.quickloot.party.ResolvedParty;

/**
 * GameTests for the drop pipeline: real block breaks through the event bus,
 * constructed drop/XP events through the GameTest seams, party distribution
 * with a fabricated membership source, the notification payload, and the
 * staged party adapters.
 *
 * <p>Every test runs synchronously inside one method invocation on the server
 * thread, so config flips and gamerule changes are atomic here - each test
 * restores what it changed in a {@code finally} block. The wallet suite lives
 * in {@link LightmansCurrencyGameTests}.</p>
 */
@GameTestHolder(QuickLoot.MOD_ID)
@PrefixGameTestTemplate(false)
public final class QuickLootGameTests {

    private QuickLootGameTests() {
    }

    /**
     * One-shot stand-in for a mod that pops a product from its own break
     * listener (Apotheosis' Boon of the Earth, issue #31): registered once on
     * first use and inert unless a test has parked a position here, so no
     * listener-removal API is needed and every other test's breaks no-op.
     */
    private static volatile ServerLevel earlySpawnerLevel;
    private static volatile BlockPos earlySpawnerPos;
    private static boolean earlySpawnerRegistered;

    private static final Consumer<BlockEvent.BreakEvent> EARLY_PRODUCT_SPAWNER = event -> {
        ServerLevel level = earlySpawnerLevel;
        BlockPos pos = earlySpawnerPos;
        if (level != null && pos != null) {
            level.addFreshEntity(itemAt(level, pos, new ItemStack(Items.DIAMOND)));
        }
    };

    /**
     * One-shot stand-in for Apotheosis' radial affix listener (issue #63):
     * registered once on first use and inert unless a test has parked its
     * center position here, so no listener-removal API is needed and every
     * other test's breaks no-op. The position check also plays the role of
     * Apotheosis' {@code breakers} cascade guard - the neighbor breaks fire
     * their own nested break events inside the same dispatch, and those carry
     * the neighbor positions, so they fall through instead of cascading.
     */
    private static volatile ServerLevel radialBreakerLevel;
    private static volatile BlockPos radialBreakerPos;
    private static boolean radialBreakerRegistered;

    private static final Consumer<BlockEvent.BreakEvent> NEIGHBOR_BREAKER = event -> {
        ServerLevel level = radialBreakerLevel;
        BlockPos pos = radialBreakerPos;
        if (level == null
                || pos == null
                || event.getLevel() != level
                || !pos.equals(event.getPos())
                || !(event.getPlayer() instanceof ServerPlayer player)) {
            return;
        }
        player.gameMode.destroyBlock(pos.offset(1, 0, 0));
        player.gameMode.destroyBlock(pos.offset(0, 0, 1));
    };

    /** The mod is loaded and the empty structure template resolves. */
    @GameTest(template = "empty")
    public static void mod_loads(GameTestHelper helper) {
        helper.succeed();
    }

    /**
     * A product spawned while the break event still dispatches (Apotheosis'
     * Boon of the Earth, issue #31) is claimed: the pending break records at
     * {@code HIGHEST}, so it exists before the listener that pops the product
     * joins it, the diamond lands in the breaker's inventory, and the entity
     * never reaches the world. Exactly one toast waits at the tick-end flush.
     */
    @GameTest(template = "empty")
    public static void productSpawnedDuringTheBreakEventIsClaimed(GameTestHelper helper) {
        ServerPlayer breaker = TestSupport.join(helper, "early-product");
        var level = helper.getLevel();
        BlockPos abs = helper.absolutePos(BlockPos.ZERO);
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.enabled.get() && config.blockDrops.get(),
                "the test assumes the block keys default on");

        // Registered once for the run and inert behind the position flag, so
        // no listener-removal API is needed and other tests' breaks no-op.
        earlySpawnerLevel = level;
        earlySpawnerPos = abs;
        try {
            if (!earlySpawnerRegistered) {
                NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false,
                        BlockEvent.BreakEvent.class, EARLY_PRODUCT_SPAWNER);
                earlySpawnerRegistered = true;
            }
            NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(
                    level, abs, Blocks.STONE.defaultBlockState(), breaker));
        } finally {
            earlySpawnerPos = null;
            earlySpawnerLevel = null;
        }

        TestSupport.check(TestSupport.countItem(breaker, Items.DIAMOND) == 1,
                "a product spawned while the break event fires must be claimed");
        TestSupport.check(TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                "the claimed product must never reach the world");

        TestSupport.endServerTick(level.getServer());
        List<InsertedPayload> toasts = TestSupport.drainInserted(breaker);
        TestSupport.check(toasts.size() == 1, "exactly one toast packet per early product");
        helper.succeed();
    }

    /**
     * A fake-player break's products reach the real player behind it (issue
     * #31): the pending resolves the fake's UUID to the online owner, so the
     * owner's inventory receives the felled logs and the fake's throwaway
     * inventory never does. Exactly one toast waits at the tick-end flush.
     */
    @GameTest(template = "empty")
    public static void fakePlayerBreakProductsReachTheRealPlayer(GameTestHelper helper) {
        ServerPlayer owner = TestSupport.join(helper, "chain-owner");
        var level = helper.getLevel();
        BlockPos abs = helper.absolutePos(BlockPos.ZERO);
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.enabled.get() && config.blockDrops.get(),
                "the test assumes the block keys default on");

        FakePlayer fake = FakePlayerFactory.get(level,
                new GameProfile(owner.getUUID(), owner.getGameProfile().getName()));
        NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(
                level, abs, Blocks.OAK_LOG.defaultBlockState(), fake));
        level.addFreshEntity(itemAt(level, abs, new ItemStack(Items.OAK_LOG, 3)));

        TestSupport.check(TestSupport.countItem(owner, Items.OAK_LOG) == 3,
                "a fake-player break's products must reach the real player");
        TestSupport.check(TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                "the products must never reach the world");

        TestSupport.endServerTick(level.getServer());
        List<InsertedPayload> toasts = TestSupport.drainInserted(owner);
        TestSupport.check(toasts.size() == 1, "exactly one toast packet for the fake break");
        helper.succeed();
    }

    /**
     * Apotheosis' radial affix (the CTRL+O mass-mining mode on this line)
     * breaks every extra block from its own LOW-priority break listener
     * through {@code gameMode.destroyBlock} (issue #63), so each extra break
     * re-fires {@code BreakEvent} inside the original break's dispatch and
     * needs its own HIGHEST pending before its drops join, while the main
     * drops ride {@code BlockDropsEvent} in-event. The stand-in listener
     * here mirrors that exact shape: two neighboring ores break while the
     * center event fires, and every product of all three breaks - items and
     * experience - must insert, with nothing left in the world. Each break
     * sends its own toast on this line ({@code BlockDropsEvent} notifies
     * in-event, unlike the forge line's tick-end merge), so three payloads.
     */
    @GameTest(template = "empty")
    public static void radialNeighborBreaksInsertEveryProduct(GameTestHelper helper) {
        ServerPlayer miner = TestSupport.join(helper, "radial-miner");
        miner.setGameMode(GameType.SURVIVAL);
        miner.getInventory().items.set(miner.getInventory().selected, new ItemStack(Items.DIAMOND_PICKAXE));
        helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);
        helper.setBlock(new BlockPos(1, 0, 0), Blocks.DIAMOND_ORE);
        helper.setBlock(new BlockPos(0, 0, 1), Blocks.DIAMOND_ORE);
        var level = helper.getLevel();
        BlockPos abs = helper.absolutePos(BlockPos.ZERO);
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.enabled.get() && config.blockDrops.get() && config.blockExperience.get(),
                "the test assumes the block keys default on");

        radialBreakerLevel = level;
        radialBreakerPos = abs;
        try {
            if (!radialBreakerRegistered) {
                NeoForge.EVENT_BUS.addListener(EventPriority.LOW, false,
                        BlockEvent.BreakEvent.class, NEIGHBOR_BREAKER);
                radialBreakerRegistered = true;
            }
            boolean broken = miner.gameMode.destroyBlock(abs);
            TestSupport.check(broken, "the center ore must break");
        } finally {
            radialBreakerPos = null;
            radialBreakerLevel = null;
        }

        TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR),
                "the center block must be gone");
        TestSupport.check(helper.getBlockState(new BlockPos(1, 0, 0)).is(Blocks.AIR),
                "the first radial neighbor must be gone");
        TestSupport.check(helper.getBlockState(new BlockPos(0, 0, 1)).is(Blocks.AIR),
                "the second radial neighbor must be gone");
        TestSupport.check(TestSupport.countItem(miner, Items.DIAMOND) == 3,
                "every radial break's drop must insert, none may reach the ground");
        TestSupport.check(miner.totalExperience > 0, "the breaks' XP must be awarded directly");
        TestSupport.check(TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                "no drop item entity may remain");
        TestSupport.check(TestSupport.entitiesNear(helper, ExperienceOrb.class).isEmpty(),
                "no experience orb may remain");

        // BlockDropsEvent notifies per break on this line: one payload each.
        TestSupport.endServerTick(level.getServer());
        List<InsertedPayload> toasts = TestSupport.drainInserted(miner);
        TestSupport.check(toasts.size() == 3, "one toast packet per radial break");
        TestSupport.check(toasts.stream().mapToInt(InsertedPayload::xp).sum() > 0,
                "the toasts must carry the mining experience");
        helper.succeed();
    }

    /**
     * A real silk-touch break inserts the ore block itself and awards no
     * experience: the drop list carries the block (loot-table silk-touch
     * condition) and the event's experience is 0, so neither raw diamonds nor
     * an XP award may appear. Regression guard for enchantment parity
     * (issue #33).
     */
    @GameTest(template = "empty")
    public static void silkTouchBreakInsertsTheBlockAndNoXp(GameTestHelper helper) {
        ServerPlayer miner = TestSupport.join(helper, "silk-miner");
        miner.setGameMode(GameType.SURVIVAL);
        ItemStack silkPick = new ItemStack(Items.DIAMOND_PICKAXE);
        var silkTouch = miner.level().registryAccess()
                .registryOrThrow(Registries.ENCHANTMENT)
                .getHolderOrThrow(Enchantments.SILK_TOUCH);
        silkPick.enchant(silkTouch, 1);
        miner.getInventory().items.set(miner.getInventory().selected, silkPick);
        helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);
        long xpBefore = miner.totalExperience;

        boolean broken = miner.gameMode.destroyBlock(helper.absolutePos(BlockPos.ZERO));
        TestSupport.check(broken, "the diamond ore must break");
        TestSupport.check(TestSupport.countItem(miner, Items.DIAMOND_ORE) == 1,
                "silk touch: the drop must be the ore block itself");
        TestSupport.check(TestSupport.countItem(miner, Items.DIAMOND) == 0,
                "silk touch: no raw diamonds may be produced");
        TestSupport.check(miner.totalExperience == xpBefore,
                "silk touch: no block XP may be awarded");
        helper.succeed();
    }

    /**
     * A real survival break of diamond ore: the drop lands in the killer's
     * inventory, the mining experience is awarded directly, and neither an
     * item entity nor an experience orb is left in the world.
     */
    @GameTest(template = "empty")
    public static void blockBreakAbsorbsDropsAndXp(GameTestHelper helper) {
        ServerPlayer miner = TestSupport.join(helper, "miner");
        miner.setGameMode(GameType.SURVIVAL);
        miner.getInventory().items.set(miner.getInventory().selected, new ItemStack(Items.DIAMOND_PICKAXE));
        helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);

        boolean broken = miner.gameMode.destroyBlock(helper.absolutePos(BlockPos.ZERO));
        TestSupport.check(broken, "the diamond ore must break");
        TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR), "the ore block must be gone");
        TestSupport.check(TestSupport.countItem(miner, Items.DIAMOND) == 1,
                "the diamond must be inserted, not dropped in the world");
        TestSupport.check(miner.totalExperience > 0, "mining XP must be awarded directly to the miner");
        TestSupport.check(TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                "no drop item entity may remain");
        TestSupport.check(TestSupport.entitiesNear(helper, ExperienceOrb.class).isEmpty(),
                "no experience orb may spawn");
        helper.succeed();
    }

    /**
     * With the master switch off the pipeline is inert: the vanilla item drop
     * and experience orb spawn exactly as if the mod were absent.
     */
    @GameTest(template = "empty")
    public static void blockBreakGatesOffSpawnsVanilla(GameTestHelper helper) {
        ServerPlayer miner = TestSupport.join(helper, "vanilla-miner");
        miner.setGameMode(GameType.SURVIVAL);
        miner.getInventory().items.set(miner.getInventory().selected, new ItemStack(Items.DIAMOND_PICKAXE));
        helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);

        var config = QuickLootConfig.SERVER;
        boolean wasEnabled = config.enabled.get();
        try {
            config.enabled.set(false);
            boolean broken = miner.gameMode.destroyBlock(helper.absolutePos(BlockPos.ZERO));
            TestSupport.check(broken, "the diamond ore must still break");
            TestSupport.check(TestSupport.countItem(miner, Items.DIAMOND) == 0,
                    "gates off: nothing may be inserted");
            TestSupport.check(!TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                    "gates off: the diamond must drop in the world like vanilla");
            TestSupport.check(!TestSupport.entitiesNear(helper, ExperienceOrb.class).isEmpty(),
                    "gates off: vanilla must spawn the experience orb");
            TestSupport.check(miner.totalExperience == 0, "gates off: no direct award");
        } finally {
            config.enabled.set(wasEnabled);
        }
        helper.succeed();
    }

    /**
     * Corpse harvest drops insert (issue #23): a recorded right-click followed
     * by a same-tick item spawn at the corpse lands in the harvester's
     * inventory and the ground item never joins the world; with
     * {@code corpseHarvest} off, or {@code mobDrops} off (the AND gate), the
     * spawn stays in the world exactly like vanilla. Both events ride the
     * real bus, so registration is proven alongside the behaviour.
     */
    @GameTest(template = "empty")
    public static void corpseHarvestInsertsSameTickSpawns(GameTestHelper helper) {
        ServerPlayer harvester = TestSupport.join(helper, "harvester");
        ServerLevel level = helper.getLevel();
        Entity corpse = helper.spawn(EntityType.ARMOR_STAND, new BlockPos(2, 0, 2));
        var config = QuickLootConfig.SERVER;
        boolean wasEnabled = config.enabled.get();
        boolean wasMob = config.mobDrops.get();
        boolean wasHarvest = config.corpseHarvest.get();
        try {
            config.enabled.set(true);
            config.mobDrops.set(true);
            config.corpseHarvest.set(true);

            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(
                    harvester, InteractionHand.MAIN_HAND, corpse));
            level.addFreshEntity(new ItemEntity(level, corpse.getX(), corpse.getY(), corpse.getZ(),
                    new ItemStack(Items.IRON_INGOT, 3)));
            TestSupport.check(TestSupport.countItem(harvester, Items.IRON_INGOT) == 3,
                    "the harvest spawn must be inserted, not dropped");
            TestSupport.check(TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                    "the absorbed item must never join the world");

            config.corpseHarvest.set(false);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(
                    harvester, InteractionHand.MAIN_HAND, corpse));
            level.addFreshEntity(new ItemEntity(level, corpse.getX(), corpse.getY(), corpse.getZ(),
                    new ItemStack(Items.GOLD_INGOT, 2)));
            TestSupport.check(TestSupport.countItem(harvester, Items.GOLD_INGOT) == 0,
                    "corpseHarvest off: nothing may be inserted");
            TestSupport.check(!TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                    "corpseHarvest off: the item must drop in the world like vanilla");

            config.corpseHarvest.set(true);
            config.mobDrops.set(false);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(
                    harvester, InteractionHand.MAIN_HAND, corpse));
            level.addFreshEntity(new ItemEntity(level, corpse.getX(), corpse.getY(), corpse.getZ(),
                    new ItemStack(Items.COBBLESTONE, 4)));
            TestSupport.check(TestSupport.countItem(harvester, Items.COBBLESTONE) == 0,
                    "mobDrops off: the AND gate must block the scoop");
            TestSupport.check(!TestSupport.entitiesNear(helper, ItemEntity.class).isEmpty(),
                    "mobDrops off: the item must drop in the world like vanilla");
        } finally {
            config.enabled.set(wasEnabled);
            config.mobDrops.set(wasMob);
            config.corpseHarvest.set(wasHarvest);
        }
        helper.succeed();
    }

    /**
     * Block experience mirrors the gates {@code popExperience} applies
     * downstream of the event: with {@code doTileDrops} off or during a block
     * snapshot restore nothing may be awarded (and the event amount stays
     * untouched); with both gates on the amount is zeroed and the breaker is
     * awarded directly. The event is never canceled in any phase.
     */
    @GameTest(template = "empty")
    public static void blockXpMirrorsVanillaGates(GameTestHelper helper) {
        ServerPlayer breaker = TestSupport.join(helper, "xp-gates");
        var level = helper.getLevel();
        var server = level.getServer();
        BlockPos abs = helper.absolutePos(BlockPos.ZERO);
        var rules = level.getGameRules();
        boolean wasDrops = rules.getBoolean(GameRules.RULE_DOBLOCKDROPS);
        boolean wasSnapshot = level.restoringBlockSnapshots;
        try {
            rules.getRule(GameRules.RULE_DOBLOCKDROPS).set(false, server);
            var gatedByRule = blockEvent(level, abs, breaker, 11);
            DropEvents.handleBlockDrops(gatedByRule);
            TestSupport.check(!gatedByRule.isCanceled(), "never canceled");
            TestSupport.check(gatedByRule.getDroppedExperience() == 11,
                    "doTileDrops off: the amount must stay for vanilla to consume");
            TestSupport.check(breaker.totalExperience == 0, "doTileDrops off: no direct award");
            TestSupport.check(gatedByRule.getDrops().isEmpty(),
                    "the fabricated items still absorb - the vanilla list would be empty here");
            rules.getRule(GameRules.RULE_DOBLOCKDROPS).set(true, server);

            level.restoringBlockSnapshots = true;
            var gatedBySnapshot = blockEvent(level, abs, breaker, 11);
            DropEvents.handleBlockDrops(gatedBySnapshot);
            TestSupport.check(!gatedBySnapshot.isCanceled(), "never canceled");
            TestSupport.check(gatedBySnapshot.getDroppedExperience() == 11,
                    "snapshot restore: the amount must stay untouched");
            TestSupport.check(breaker.totalExperience == 0, "snapshot restore: no direct award");
            level.restoringBlockSnapshots = false;

            var open = blockEvent(level, abs, breaker, 11);
            DropEvents.handleBlockDrops(open);
            TestSupport.check(!open.isCanceled(), "never canceled");
            TestSupport.check(open.getDroppedExperience() == 0,
                    "gates on: zeroed so popExperience becomes a no-op");
            TestSupport.check(breaker.totalExperience == 11, "gates on: awarded directly to the breaker");
            TestSupport.check(open.getDrops().isEmpty(), "the drop must be absorbed");
        } finally {
            rules.getRule(GameRules.RULE_DOBLOCKDROPS).set(wasDrops, server);
            level.restoringBlockSnapshots = wasSnapshot;
        }
        helper.succeed();
    }

    /**
     * The block item and block experience switches are independent axes too
     * (issue #13): drops off with XP on awards directly while the list stays
     * for vanilla, drops on with XP off absorbs while the amount stays, and
     * both off leaves the event alone.
     */
    @GameTest(template = "empty")
    public static void blockDropAndXpKeysAreIndependent(GameTestHelper helper) {
        ServerPlayer breaker = TestSupport.join(helper, "xp-blk-keys");
        var level = helper.getLevel();
        BlockPos abs = helper.absolutePos(BlockPos.ZERO);
        var config = QuickLootConfig.SERVER;
        boolean wasDrops = config.blockDrops.get();
        boolean wasXp = config.blockExperience.get();
        try {
            config.blockDrops.set(false);
            config.blockExperience.set(true);
            var xpFirst = blockEvent(level, abs, breaker, 11);
            DropEvents.handleBlockDrops(xpFirst);
            TestSupport.check(!xpFirst.isCanceled(), "never canceled");
            TestSupport.check(!xpFirst.getDrops().isEmpty(),
                    "blockDrops off: the drop list stays for vanilla");
            TestSupport.check(xpFirst.getDroppedExperience() == 0,
                    "blockExperience on: zeroed so popExperience is a no-op");
            TestSupport.check(breaker.totalExperience == 11,
                    "blockExperience on: awarded directly to the breaker");

            config.blockDrops.set(true);
            config.blockExperience.set(false);
            var dropsFirst = blockEvent(level, abs, breaker, 11);
            DropEvents.handleBlockDrops(dropsFirst);
            TestSupport.check(dropsFirst.getDrops().isEmpty(),
                    "blockDrops on: the drop must be absorbed");
            TestSupport.check(dropsFirst.getDroppedExperience() == 11,
                    "blockExperience off: the amount stays for vanilla");
            TestSupport.check(breaker.totalExperience == 11,
                    "blockExperience off: no further award");

            config.blockDrops.set(false);
            config.blockExperience.set(false);
            var untouched = blockEvent(level, abs, breaker, 11);
            DropEvents.handleBlockDrops(untouched);
            TestSupport.check(!untouched.getDrops().isEmpty(),
                    "both off: the drop list stays for vanilla");
            TestSupport.check(untouched.getDroppedExperience() == 11,
                    "both off: the amount stays for vanilla");
            TestSupport.check(breaker.totalExperience == 11, "both off: no award");
        } finally {
            config.blockDrops.set(wasDrops);
            config.blockExperience.set(wasXp);
        }
        helper.succeed();
    }

    /**
     * The living-drop and living-XP handlers are wired to the real event bus:
     * posting both events for one kill (experience first, as vanilla fires
     * them) awards the XP directly, absorbs the drop, zeroes the orb amount
     * and cancels nothing - with the real (staged) party registry resolving
     * the fresh killer as a solo player.
     */
    @GameTest(template = "empty")
    public static void livingEventsFlowThroughTheBus(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "bus-killer");
        var level = helper.getLevel();
        var victim = helper.makeMockPlayer(GameType.CREATIVE);

        var xpEvent = new LivingExperienceDropEvent(victim, killer, 30);
        NeoForge.EVENT_BUS.post(xpEvent);
        TestSupport.check(!xpEvent.isCanceled(), "the XP event must never be canceled");
        TestSupport.check(xpEvent.getDroppedExperience() == 0, "the orb amount must be zeroed");
        TestSupport.check(killer.totalExperience == 30, "the killer must be awarded the full share directly");

        var drops = new ArrayList<ItemEntity>();
        drops.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND)));
        var dropsEvent = new LivingDropsEvent(victim, level.damageSources().playerAttack(killer), drops, true);
        NeoForge.EVENT_BUS.post(dropsEvent);
        TestSupport.check(!dropsEvent.isCanceled(), "the drops event must never be canceled");
        TestSupport.check(dropsEvent.getDrops().isEmpty(), "the drop must be absorbed");
        TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 1,
                "the diamond must land with the killer");
        helper.succeed();
    }

    /**
     * The mob item and mob experience switches are independent axes (issue
     * #13): items insert while XP stays vanilla, XP awards directly while
     * items stay vanilla, and with both off neither event is touched.
     */
    @GameTest(template = "empty")
    public static void mobDropAndXpKeysAreIndependent(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "xp-mob-keys");
        var config = QuickLootConfig.SERVER;
        boolean wasDrops = config.mobDrops.get();
        boolean wasXp = config.mobExperience.get();
        var victim = helper.makeMockPlayer(GameType.CREATIVE);
        var level = helper.getLevel();
        try {
            config.mobDrops.set(true);
            config.mobExperience.set(false);
            var dropsA = new ArrayList<ItemEntity>();
            dropsA.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND)));
            var dropsEventA = new LivingDropsEvent(
                    victim, level.damageSources().playerAttack(killer), dropsA, true);
            DropEvents.handleLivingDrops(dropsEventA, null);
            TestSupport.check(dropsEventA.getDrops().isEmpty(),
                    "XP off: the item side must still absorb");
            TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 1,
                    "XP off: the diamond lands with the killer");
            var xpEventA = new LivingExperienceDropEvent(victim, killer, 30);
            DropEvents.handleLivingXpDrop(xpEventA, null);
            TestSupport.check(!xpEventA.isCanceled(), "never canceled");
            TestSupport.check(xpEventA.getDroppedExperience() == 30,
                    "mobExperience off: the orb amount stays for vanilla");
            TestSupport.check(killer.totalExperience == 0, "mobExperience off: no direct award");

            config.mobDrops.set(false);
            config.mobExperience.set(true);
            var dropsB = new ArrayList<ItemEntity>();
            dropsB.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND)));
            var dropsEventB = new LivingDropsEvent(
                    victim, level.damageSources().playerAttack(killer), dropsB, true);
            DropEvents.handleLivingDrops(dropsEventB, null);
            TestSupport.check(dropsEventB.getDrops().size() == 1,
                    "mobDrops off: the drop list stays for vanilla");
            var xpEventB = new LivingExperienceDropEvent(victim, killer, 30);
            DropEvents.handleLivingXpDrop(xpEventB, null);
            TestSupport.check(xpEventB.getDroppedExperience() == 0,
                    "mobExperience on: zeroed so the orb spawn is a no-op");
            TestSupport.check(killer.totalExperience == 30,
                    "mobExperience on: awarded directly to the killer");

            config.mobDrops.set(false);
            config.mobExperience.set(false);
            var dropsC = new ArrayList<ItemEntity>();
            dropsC.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND)));
            var dropsEventC = new LivingDropsEvent(
                    victim, level.damageSources().playerAttack(killer), dropsC, true);
            DropEvents.handleLivingDrops(dropsEventC, null);
            var xpEventC = new LivingExperienceDropEvent(victim, killer, 30);
            DropEvents.handleLivingXpDrop(xpEventC, null);
            TestSupport.check(dropsEventC.getDrops().size() == 1,
                    "both off: the drop list stays for vanilla");
            TestSupport.check(xpEventC.getDroppedExperience() == 30,
                    "both off: the orb amount stays for vanilla");
            TestSupport.check(killer.totalExperience == 30, "both off: no award");
        } finally {
            config.mobDrops.set(wasDrops);
            config.mobExperience.set(wasXp);
        }
        helper.succeed();
    }

    /**
     * FREE_FOR_ALL with SPLIT_EQUALLY through the fake-bridge seam: three
     * diamonds split two to the killer (primary, takes the remainder) and one
     * to the member, fully absorbed, never canceled.
     */
    @GameTest(template = "empty")
    public static void partyFreeForAllSplitShares(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "ffa-killer");
        ServerPlayer member = TestSupport.join(helper, "ffa-member");
        var config = QuickLootConfig.SERVER;
        var wasRule = config.partyLootRule.get();
        var wasAmount = config.partyLootAmount.get();
        try {
            config.partyLootRule.set(PartyRule.FREE_FOR_ALL);
            config.partyLootAmount.set(PartyAmount.SPLIT_EQUALLY);

            var level = helper.getLevel();
            var victim = helper.makeMockPlayer(GameType.CREATIVE);
            var drops = new ArrayList<ItemEntity>();
            drops.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 3)));
            var event = new LivingDropsEvent(
                    victim, level.damageSources().playerAttack(killer), drops, true);
            DropEvents.handleLivingDrops(event, fixedParty(killer, member));

            TestSupport.check(!event.isCanceled(), "never canceled");
            TestSupport.check(event.getDrops().isEmpty(), "the stack must be fully absorbed");
            TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 2,
                    "the primary (killer) takes the remainder share: 2 of 3");
            TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 1,
                    "the member takes an equal share: 1 of 3");
        } finally {
            config.partyLootRule.set(wasRule);
            config.partyLootAmount.set(wasAmount);
        }
        helper.succeed();
    }

    /**
     * Install-with-defaults behaviour with a real two-member party behind the
     * seam: KILLING_BLOW + OWNER_ONLY pays only the killer, and a party whose
     * second member is offline collapses to the same solo outcome instead of
     * failing.
     */
    @GameTest(template = "empty")
    public static void partyDefaultsKeepKillerSolo(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "solo-killer");
        ServerPlayer member = TestSupport.join(helper, "solo-member");
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.partyLootRule.get() == PartyRule.KILLING_BLOW
                        && config.partyLootAmount.get() == PartyAmount.OWNER_ONLY,
                "the test assumes install-default party rules");

        var level = helper.getLevel();
        var source = level.damageSources();
        var victimOne = helper.makeMockPlayer(GameType.CREATIVE);
        var first = new ArrayList<ItemEntity>();
        first.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 5)));
        DropEvents.handleLivingDrops(
                new LivingDropsEvent(victimOne, source.playerAttack(killer), first, true),
                fixedParty(killer, member));
        TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 5,
                "KILLING_BLOW: the killer receives the whole stack");
        TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 0,
                "KILLING_BLOW: the member receives nothing");

        var victimTwo = helper.makeMockPlayer(GameType.CREATIVE);
        var second = new ArrayList<ItemEntity>();
        second.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 4)));
        var offlineParty = fixedParty(List.of(killer.getUUID(), UUID.randomUUID()));
        var event = new LivingDropsEvent(victimTwo, source.playerAttack(killer), second, true);
        DropEvents.handleLivingDrops(event, offlineParty);
        TestSupport.check(!event.isCanceled(), "never canceled");
        TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 9,
                "an offline member collapses the plan to solo - the killer still receives everything");
        TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 0,
                "the online member is unaffected");
        helper.succeed();
    }

    /**
     * ROUND_ROBIN consumes exactly one rotation per kill: the first kill's
     * experience and drops (two events, one victim - the memo must reuse the
     * plan) both go to rotation slot 0, and only the second kill moves the
     * loot to slot 1. OWNER_ONLY keeps each recipient's payout whole.
     */
    @GameTest(template = "empty")
    public static void partyRoundRobinAdvancesOncePerKill(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "rr-killer");
        ServerPlayer member = TestSupport.join(helper, "rr-member");
        var config = QuickLootConfig.SERVER;
        var wasRule = config.partyLootRule.get();
        var wasAmount = config.partyLootAmount.get();
        try {
            config.partyLootRule.set(PartyRule.ROUND_ROBIN);
            config.partyLootAmount.set(PartyAmount.OWNER_ONLY);
            var party = fixedParty(killer, member);
            var level = helper.getLevel();
            var source = level.damageSources();

            var victim = helper.makeMockPlayer(GameType.CREATIVE);
            var xpEvent = new LivingExperienceDropEvent(victim, killer, 10);
            DropEvents.handleLivingXpDrop(xpEvent, party);
            TestSupport.check(!xpEvent.isCanceled(), "the XP event must never be canceled");
            TestSupport.check(xpEvent.getDroppedExperience() == 0, "the orb amount must be zeroed");
            TestSupport.check(killer.totalExperience == 10, "rotation slot 0 is the killer");

            var firstDrops = new ArrayList<ItemEntity>();
            firstDrops.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 4)));
            DropEvents.handleLivingDrops(
                    new LivingDropsEvent(victim, source.playerAttack(killer), firstDrops, true), party);
            TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 4,
                    "the same kill's drops reuse the plan resolved by the XP event");
            TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 0,
                    "one rotation per kill: the member must not also receive the first kill");

            var victimTwo = helper.makeMockPlayer(GameType.CREATIVE);
            var secondDrops = new ArrayList<ItemEntity>();
            secondDrops.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 7)));
            DropEvents.handleLivingDrops(
                    new LivingDropsEvent(victimTwo, source.playerAttack(killer), secondDrops, true), party);
            TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 7,
                    "the second kill advances rotation exactly once - slot 1 is the member");
            TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 4,
                    "the second kill pays the killer nothing more");
        } finally {
            config.partyLootRule.set(wasRule);
            config.partyLootAmount.set(wasAmount);
        }
        helper.succeed();
    }

    /**
     * Per-party addon-setting overrides drive distribution while the server
     * config keeps its install defaults (issue #21): FREE_FOR_ALL +
     * SPLIT_EQUALLY from the bridge's override map split items AND experience
     * to both members, an {@code enabled=false} override restores solo even
     * with {@code party.enabled} on, and the global switch stays the master -
     * off server-side no override can opt a party back in. Better Party's
     * settings definitions must already be registered from mod construction.
     */
    @GameTest(template = "empty")
    public static void partyOverridesDriveDistribution(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "ovr-killer");
        ServerPlayer member = TestSupport.join(helper, "ovr-member");
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.partyLootRule.get() == PartyRule.KILLING_BLOW
                        && config.partyLootAmount.get() == PartyAmount.OWNER_ONLY,
                "the test assumes install-default party rules");
        boolean wasEnabled = config.partyEnabled.get();
        try {
            // Definitions register at mod construction, before any settings
            // write can reach Better Party's validator (issue #21).
            TestSupport.check(
                    BetterPartyAddonSettings.definition(PartySettingOverrides.KEY_ENABLED).isPresent(),
                    "the enabled definition must be registered");
            TestSupport.check(
                    BetterPartyAddonSettings.definition(PartySettingOverrides.KEY_LOOT_RULE).isPresent(),
                    "the loot-rule definition must be registered");
            TestSupport.check(
                    BetterPartyAddonSettings.definition(PartySettingOverrides.KEY_LOOT_AMOUNT).isPresent(),
                    "the loot-amount definition must be registered");
            BetterPartyAdapter.registerAddonSettings();
            TestSupport.check(
                    BetterPartyAddonSettings.definition(PartySettingOverrides.KEY_LOOT_RULE).isPresent(),
                    "re-registration must be idempotent and leave the definition in place");

            var level = helper.getLevel();
            var source = level.damageSources();
            var splitOverrides = Map.of(
                    PartySettingOverrides.KEY_LOOT_RULE, "FREE_FOR_ALL",
                    PartySettingOverrides.KEY_LOOT_AMOUNT, "SPLIT_EQUALLY");
            var party = fixedParty(List.of(killer.getUUID(), member.getUUID()), splitOverrides);

            // Items: 3 diamonds split 2/1 although the config says
            // KILLING_BLOW / OWNER_ONLY.
            var victimOne = helper.makeMockPlayer(GameType.CREATIVE);
            var first = new ArrayList<ItemEntity>();
            first.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 3)));
            DropEvents.handleLivingDrops(
                    new LivingDropsEvent(victimOne, source.playerAttack(killer), first, true), party);
            TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 2,
                    "the override must split the stack: the killer takes the remainder share, 2 of 3");
            TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 1,
                    "the override must split the stack: the member takes 1 of 3");

            // Experience rides the same memoized plan: 10 points split 5/5.
            var xpEvent = new LivingExperienceDropEvent(victimOne, killer, 10);
            DropEvents.handleLivingXpDrop(xpEvent, party);
            TestSupport.check(xpEvent.getDroppedExperience() == 0, "the orb amount must be zeroed");
            TestSupport.check(killer.totalExperience == 5, "the killer's overridden XP share is 5");
            TestSupport.check(member.totalExperience == 5, "the member's overridden XP share is 5");

            // enabled=false restores solo for that party while the config
            // still says enabled=true.
            var optOutOverrides = Map.of(
                    PartySettingOverrides.KEY_LOOT_RULE, "FREE_FOR_ALL",
                    PartySettingOverrides.KEY_LOOT_AMOUNT, "SPLIT_EQUALLY",
                    PartySettingOverrides.KEY_ENABLED, "false");
            var optOut = fixedParty(List.of(killer.getUUID(), member.getUUID()), optOutOverrides);
            var victimTwo = helper.makeMockPlayer(GameType.CREATIVE);
            var second = new ArrayList<ItemEntity>();
            second.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 4)));
            DropEvents.handleLivingDrops(
                    new LivingDropsEvent(victimTwo, source.playerAttack(killer), second, true), optOut);
            TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 6,
                    "an enabled=false override collapses the kill to solo: the killer takes all 4");
            TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 1,
                    "an enabled=false override leaves the member's earlier share untouched");

            // The global switch is the master: off server-side, no override
            // opts the party back in.
            config.partyEnabled.set(false);
            var victimThree = helper.makeMockPlayer(GameType.CREATIVE);
            var third = new ArrayList<ItemEntity>();
            third.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 5)));
            DropEvents.handleLivingDrops(
                    new LivingDropsEvent(victimThree, source.playerAttack(killer), third, true), party);
            TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 11,
                    "party.enabled=false is the master switch: the killer still takes everything");
            TestSupport.check(TestSupport.countItem(member, Items.DIAMOND) == 1,
                    "the member receives nothing while party loot is off server-side");
        } finally {
            config.partyEnabled.set(wasEnabled);
        }
        helper.succeed();
    }

    /**
     * FTB Teams' registered team properties carry the same overrides (issue
     * #21): a fresh party's property collection holds all three, an untouched
     * team reports the inherit sentinel (absent from the override map, so the
     * server config wins), and explicit choices ride through the adapter into
     * the parser.
     */
    @GameTest(template = "empty")
    public static void ftbTeamSettingsRoundTrip(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "ftb-ovr-killer");
        var server = helper.getLevel().getServer();
        try {
            var api = FTBTeamsAPI.api();
            TestSupport.check(api.isManagerLoaded(), "the FTB Teams manager must be loaded");
            var team = api.getManager().createPartyTeam(killer, "ql-ftb-ovr", "", Color4I.WHITE);

            var collected = new HashSet<String>();
            team.getProperties().forEach((property, value) -> collected.add(property.getId().toString()));
            TestSupport.check(collected.contains("quick_loot:enabled")
                            && collected.contains("quick_loot:loot_rule")
                            && collected.contains("quick_loot:loot_amount"),
                    "the fresh team's property collection must hold all three registered properties");

            Map<String, String> untouched = FtbTeamsAdapter.INSTANCE.settingOverrides(server, team.getId());
            TestSupport.check(!untouched.containsKey(PartySettingOverrides.KEY_LOOT_RULE)
                            && !untouched.containsKey(PartySettingOverrides.KEY_LOOT_AMOUNT),
                    "an untouched team reports the inherit sentinel: no rule or amount override");
            TestSupport.check("true".equals(untouched.get(PartySettingOverrides.KEY_ENABLED)),
                    "the switch surfaces its default");
            TestSupport.check(
                    PartySettingOverrides.lootRule(untouched, PartyRule.ROUND_ROBIN) == PartyRule.ROUND_ROBIN,
                    "the server config wins while the team never chose");

            team.setProperty(FtbTeamsAdapter.LOOT_RULE_PROPERTY, "FREE_FOR_ALL");
            team.setProperty(FtbTeamsAdapter.LOOT_AMOUNT_PROPERTY, "SPLIT_EQUALLY");
            Map<String, String> chosen = FtbTeamsAdapter.INSTANCE.settingOverrides(server, team.getId());
            TestSupport.check(
                    PartySettingOverrides.lootRule(chosen, PartyRule.KILLING_BLOW) == PartyRule.FREE_FOR_ALL,
                    "an explicit rule choice overrides the config fallback");
            TestSupport.check(
                    PartySettingOverrides.lootAmount(chosen, PartyAmount.OWNER_ONLY) == PartyAmount.SPLIT_EQUALLY,
                    "an explicit amount choice overrides the config fallback");

            TestSupport.check(
                    FtbTeamsAdapter.INSTANCE.settingOverrides(server, UUID.randomUUID()).isEmpty(),
                    "an unknown party id reads as no overrides");
        } catch (CommandSyntaxException cannotCreateParty) {
            throw new IllegalStateException("the FTB Teams test party could not be created", cannotCreateParty);
        }
        helper.succeed();
    }

    /** The notification payload round-trips stacks and experience through its stream codec. */
    @GameTest(template = "empty")
    public static void insertedPayloadRoundTrips(GameTestHelper helper) {
        var buffer = new RegistryFriendlyByteBuf(
                Unpooled.buffer(), helper.getLevel().getServer().registryAccess(),
                ConnectionType.NEOFORGE);
        try {
            var original = new InsertedPayload(
                    List.of(new ItemStack(Items.DIAMOND, 7), new ItemStack(Items.EMERALD)), 42);
            InsertedPayload.STREAM_CODEC.encode(buffer, original);
            var decoded = InsertedPayload.STREAM_CODEC.decode(buffer);
            TestSupport.check(decoded.xp() == 42, "the experience must round-trip");
            TestSupport.check(decoded.stacks().size() == 2, "both stacks must round-trip");
            TestSupport.check(ItemStack.matches(decoded.stacks().get(0), original.stacks().get(0)),
                    "the diamond stack must survive the round-trip");
            TestSupport.check(ItemStack.matches(decoded.stacks().get(1), original.stacks().get(1)),
                    "the emerald stack must survive the round-trip");
        } finally {
            buffer.release();
        }
        helper.succeed();
    }

    /**
     * Adapter smoke over the staged party mods: AUTO prefers Better Party,
     * each explicit source constructs its own adapter, a player in no party
     * resolves empty through every one of them, and disabling party loot
     * tears the registry down to null.
     */
    @GameTest(template = "empty")
    public static void partyAdaptersConstructAndResolve(GameTestHelper helper) {
        var config = QuickLootConfig.SERVER;
        var server = helper.getLevel().getServer();
        var wasSource = config.partySource.get();
        boolean wasEnabled = config.partyEnabled.get();
        try {
            TestSupport.check(config.partySource.get() == PartySource.AUTO, "the test assumes AUTO default");
            PartyBridge auto = PartyBridgeRegistry.current();
            TestSupport.check(auto != null && "better_party".equals(auto.modId()),
                    "AUTO must prefer Better Party while it is staged");

            config.partySource.set(PartySource.OPAC);
            PartyBridge opac = PartyBridgeRegistry.current();
            TestSupport.check(opac != null && "openpartiesandclaims".equals(opac.modId()),
                    "OPaC must construct when selected");
            TestSupport.check(opac.resolve(server, UUID.randomUUID()).isEmpty(),
                    "a player in no party resolves empty");

            config.partySource.set(PartySource.FTB_TEAMS);
            PartyBridge ftb = PartyBridgeRegistry.current();
            TestSupport.check(ftb != null && "ftbteams".equals(ftb.modId()),
                    "FTB Teams must construct when selected");
            TestSupport.check(ftb.resolve(server, UUID.randomUUID()).isEmpty(),
                    "a player in no party resolves empty");

            config.partySource.set(PartySource.BETTER_PARTY);
            PartyBridge betterParty = PartyBridgeRegistry.current();
            TestSupport.check(betterParty != null && "better_party".equals(betterParty.modId()),
                    "Better Party must construct when selected");
            TestSupport.check(betterParty.resolve(server, UUID.randomUUID()).isEmpty(),
                    "a player in no party resolves empty");

            config.partyEnabled.set(false);
            TestSupport.check(PartyBridgeRegistry.current() == null,
                    "partyEnabled off must disable every source");
        } finally {
            config.partySource.set(wasSource);
            config.partyEnabled.set(wasEnabled);
        }
        helper.succeed();
    }

    /** A fabricated membership source: the given players are one party, everyone else is alone. */
    private static PartyBridge fixedParty(ServerPlayer... members) {
        List<UUID> ids = Arrays.stream(members).map(member -> member.getUUID()).toList();
        return fixedParty(ids);
    }

    /** A fabricated membership source over raw ids, for parties with offline members. */
    private static PartyBridge fixedParty(List<UUID> ids) {
        return fixedParty(ids, Map.of());
    }

    /**
     * The same source with addon-setting overrides (issue #21): only the
     * bridge's own party id answers, exactly like a real settings system.
     */
    private static PartyBridge fixedParty(List<UUID> ids, Map<String, String> overrides) {
        UUID partyId = UUID.randomUUID();
        return new PartyBridge() {
            @Override
            public String modId() {
                return "game_test_fixed_party";
            }

            @Override
            public Optional<ResolvedParty> resolve(MinecraftServer server, UUID player) {
                return ids.contains(player) ? Optional.of(new ResolvedParty(partyId, ids)) : Optional.empty();
            }

            @Override
            public Map<String, String> settingOverrides(MinecraftServer server, UUID id) {
                return id.equals(partyId) ? overrides : Map.of();
            }
        };
    }

    private static ItemEntity itemAt(ServerLevel level, BlockPos absolutePos, ItemStack stack) {
        Vec3 pos = Vec3.atBottomCenterOf(absolutePos);
        return new ItemEntity(level, pos.x, pos.y, pos.z, stack);
    }

    private static BlockDropsEvent blockEvent(
            ServerLevel level, BlockPos absolutePos, ServerPlayer breaker, int experience) {
        var drops = new ArrayList<ItemEntity>();
        drops.add(itemAt(level, absolutePos, new ItemStack(Items.STONE)));
        var event = new BlockDropsEvent(level, absolutePos, Blocks.STONE.defaultBlockState(),
                null, drops, breaker, ItemStack.EMPTY);
        event.setDroppedExperience(experience);
        return event;
    }
}
