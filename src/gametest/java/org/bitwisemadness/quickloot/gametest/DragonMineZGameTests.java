package org.bitwisemadness.quickloot.gametest;

import com.dragonminez.common.combat.util.KiTerrainDestruction;
import com.dragonminez.common.init.MainDamageTypes;
import com.dragonminez.common.network.C2S.ReserveFirstHotbarSlotC2S;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.event.entity.living.LivingDropsEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.bitwisemadness.quickloot.QuickLoot;
import org.bitwisemadness.quickloot.compat.DragonMineZIntegration;
import org.bitwisemadness.quickloot.config.QuickLootConfig;
import org.bitwisemadness.quickloot.loot.DropEvents;
import org.bitwisemadness.quickloot.loot.DropInserter;
import org.bitwisemadness.quickloot.net.InsertedPayload;

/**
 * GameTests for the DragonMine Z ki integration (issue #29): DMZ's terrain
 * job is driven directly through its public {@code carve} entry - the same
 * call its wave, blast, explosion and hellzone attacks funnel through - so the
 * mixin seam, the config gates, the per-attack cap and the Loot Journal toast
 * are all exercised without scripting a real projectile flight. The kill half
 * is proven with a real DMZ {@code kiblast} damage source, which is the exact
 * shape every ki kill arrives in.
 *
 * <p>DragonMine Z is staged through {@code gametestMods} with its three
 * mandatory dependencies, so the mixin config registers in this run exactly
 * as it does for a pack that ships DMZ.</p>
 */
@GameTestHolder(QuickLoot.MOD_ID)
@PrefixGameTestTemplate(false)
public final class DragonMineZGameTests {

    private DragonMineZGameTests() {
    }

    /**
     * A ki-destroyed block drops into the attacker, awards its XP and toasts
     * once. Own batch: the ki suite writes config keys, and Forge's live
     * config reload (triggered by those writes on the watcher thread) races
     * other tests' reads - batches run sequentially, so this churn can no
     * longer land inside another test's body.
     */
    @GameTest(template = "empty", batch = "quickloot_ki_insert")
    public static void kiDestroyedBlocksInsertAndAward(GameTestHelper helper) {
        ServerPlayer attacker = TestSupport.join(helper, "ki-drops");
        var level = helper.getLevel();
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.enabled.get() && config.blockDrops.get()
                        && config.kiBlocks.get() && config.blockExperience.get(),
                "the test assumes the block keys default on");
        helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);
        long xpBefore = attacker.totalExperience;

        KiTerrainDestruction.carve(
                level, helper.absolutePos(BlockPos.ZERO), 0.0F, 1.5F, Block.UPDATE_CLIENTS, attacker);

        TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR),
                "the ki blast must destroy the block");
        TestSupport.check(TestSupport.countItem(attacker, Items.DIAMOND) == 1,
                "the destroyed block's drop must land in the attacker's inventory");
        TestSupport.check(attacker.totalExperience > xpBefore,
                "the destroyed block's experience must be awarded to the attacker");

        // The Loot Journal toast waits for the tick-end flush, like a break's.
        TestSupport.endServerTick(level.getServer());
        List<InsertedPayload> toasts = TestSupport.drainInserted(attacker);
        TestSupport.check(toasts.size() == 1, "exactly one toast packet per ki destruction flush");
        helper.succeed();
    }

    /**
     * The block keys each flip the ki path alone: {@code kiBlocks} off keeps
     * DMZ's native drop-less destruction, {@code blockDrops} off produces no
     * items, and {@code blockExperience} off produces no award - and the
     * block is destroyed in every phase either way, because that is DMZ's own
     * pipeline doing the work.
     */
    @GameTest(template = "empty", batch = "quickloot_ki_keys")
    public static void kiKeysFlipBehaviour(GameTestHelper helper) {
        ServerPlayer attacker = TestSupport.join(helper, "ki-keys");
        var level = helper.getLevel();
        var config = QuickLootConfig.SERVER;
        boolean wasKi = config.kiBlocks.get();
        boolean wasDrops = config.blockDrops.get();
        boolean wasXp = config.blockExperience.get();
        try {
            config.kiBlocks.set(false);
            helper.setBlock(BlockPos.ZERO, Blocks.STONE);
            KiTerrainDestruction.carve(level, helper.absolutePos(BlockPos.ZERO),
                    0.0F, 1.5F, Block.UPDATE_CLIENTS, attacker);
            TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR),
                    "kiBlocks off: the blast still destroys the block");
            TestSupport.check(TestSupport.countItem(attacker, Items.COBBLESTONE) == 0,
                    "kiBlocks off: no drop may be produced at all");

            config.kiBlocks.set(true);
            config.blockDrops.set(false);
            helper.setBlock(BlockPos.ZERO, Blocks.STONE);
            KiTerrainDestruction.carve(level, helper.absolutePos(BlockPos.ZERO),
                    0.0F, 1.5F, Block.UPDATE_CLIENTS, attacker);
            TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR),
                    "blockDrops off: the blast still destroys the block");
            TestSupport.check(TestSupport.countItem(attacker, Items.COBBLESTONE) == 0,
                    "blockDrops off: no drop may be produced");

            config.blockDrops.set(true);
            config.blockExperience.set(false);
            helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);
            long xpBefore = attacker.totalExperience;
            KiTerrainDestruction.carve(level, helper.absolutePos(BlockPos.ZERO),
                    0.0F, 1.5F, Block.UPDATE_CLIENTS, attacker);
            TestSupport.check(TestSupport.countItem(attacker, Items.DIAMOND) == 1,
                    "blockExperience off: the drop is still produced");
            TestSupport.check(attacker.totalExperience == xpBefore,
                    "blockExperience off: no experience may be awarded");

            TestSupport.endServerTick(level.getServer());
            List<InsertedPayload> toasts = TestSupport.drainInserted(attacker);
            TestSupport.check(toasts.size() == 1,
                    "one flush, one toast packet across the whole phase run");
        } finally {
            config.kiBlocks.set(wasKi);
            config.blockDrops.set(wasDrops);
            config.blockExperience.set(wasXp);
        }
        helper.succeed();
    }

    /**
     * The {@code doKiBlastDrops} gamerule (issue #59): with it off, a ki
     * blast still destroys the block - that is DMZ's own pipeline, governed
     * by its grief rules - but quick-loot produces nothing for it: no drop,
     * no experience, no Loot Journal toast. Back on, the ordinary scoop path
     * applies again. Own batch: the flip is level-wide, so no other ki test
     * may run against the same level while the rule is off; the finally
     * restores whatever it found, default {@code true}.
     */
    @GameTest(template = "empty", batch = "quickloot_ki_gamerule")
    public static void kiBlastDropsGameruleGatesTheScoop(GameTestHelper helper) {
        ServerPlayer attacker = TestSupport.join(helper, "ki-gamerule");
        var level = helper.getLevel();
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.enabled.get() && config.blockDrops.get()
                        && config.kiBlocks.get() && config.blockExperience.get(),
                "the test assumes the block keys default on");
        var rule = level.getGameRules().getRule(DragonMineZIntegration.kiBlastDropsRule());
        TestSupport.check(rule != null, "doKiBlastDrops must be registered while DMZ is loaded");
        boolean wasOn = rule.get();
        try {
            rule.set(false, level.getServer());
            helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);
            long xpBefore = attacker.totalExperience;
            KiTerrainDestruction.carve(level, helper.absolutePos(BlockPos.ZERO),
                    0.0F, 1.5F, Block.UPDATE_CLIENTS, attacker);
            TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR),
                    "gamerule off: the blast still destroys the block");
            TestSupport.check(TestSupport.countItem(attacker, Items.DIAMOND) == 0,
                    "gamerule off: no drop may be produced");
            TestSupport.check(attacker.totalExperience == xpBefore,
                    "gamerule off: no experience may be awarded");
            TestSupport.endServerTick(level.getServer());
            TestSupport.check(TestSupport.drainInserted(attacker).isEmpty(),
                    "gamerule off: no Loot Journal toast may be sent");

            rule.set(true, level.getServer());
            helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);
            xpBefore = attacker.totalExperience;
            KiTerrainDestruction.carve(level, helper.absolutePos(BlockPos.ZERO),
                    0.0F, 1.5F, Block.UPDATE_CLIENTS, attacker);
            TestSupport.check(TestSupport.countItem(attacker, Items.DIAMOND) == 1,
                    "gamerule on: the drop must land in the attacker again");
            TestSupport.check(attacker.totalExperience > xpBefore,
                    "gamerule on: the experience must be awarded again");
            TestSupport.endServerTick(level.getServer());
            TestSupport.check(TestSupport.drainInserted(attacker).size() == 1,
                    "gamerule on: exactly one toast must be sent again");
        } finally {
            rule.set(wasOn, level.getServer());
        }
        helper.succeed();
    }

    /** One attack may only produce {@code kiBlocksMaxDrops} worth of drops; the rest destroys natively. */
    @GameTest(template = "empty", batch = "quickloot_ki_cap")
    public static void kiDropCapBoundsOneAttack(GameTestHelper helper) {
        ServerPlayer attacker = TestSupport.join(helper, "ki-cap");
        var level = helper.getLevel();
        var config = QuickLootConfig.SERVER;
        int wasCap = config.kiBlocksMaxDrops.get();
        try {
            config.kiBlocksMaxDrops.set(1);
            // Own the first block the job's section scan reaches (x, then z,
            // then y): terrain below the structure sits inside the blast at
            // relative y = -1 and must not consume the cap before our own.
            helper.setBlock(new BlockPos(0, -1, 0), Blocks.STONE);
            helper.setBlock(BlockPos.ZERO, Blocks.STONE);
            helper.setBlock(new BlockPos(1, 0, 0), Blocks.STONE);
            helper.setBlock(new BlockPos(2, 0, 0), Blocks.STONE);

            KiTerrainDestruction.carve(level, helper.absolutePos(new BlockPos(1, 0, 0)),
                    0.0F, 1.6F, Block.UPDATE_CLIENTS, attacker);

            TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR)
                            && helper.getBlockState(new BlockPos(1, 0, 0)).is(Blocks.AIR)
                            && helper.getBlockState(new BlockPos(2, 0, 0)).is(Blocks.AIR),
                    "blocks beyond the cap are still destroyed");
            int cobble = TestSupport.countItem(attacker, Items.COBBLESTONE);
            TestSupport.check(cobble == 1,
                    "the cap bounds the drops of one attack to its allowance (got " + cobble
                            + ", cap=" + config.kiBlocksMaxDrops.get() + ")");
        } finally {
            config.kiBlocksMaxDrops.set(wasCap);
        }
        helper.succeed();
    }

    /**
     * Silk touch and fortune ride the ki path's held tool (issue #33): with a
     * silk-touch pickaxe in hand the carved ore must come back as the block
     * itself - never raw diamonds - and must earn no block XP, exactly as a
     * swing of that tool would. Fortune shares the identical
     * {@code getEnchantmentLevel} extraction one line below in
     * {@code scoopKiBlock}, so the loot context and the exp roll both see the
     * held enchantments through the same plumbing this test exercises.
     */
    @GameTest(template = "empty", batch = "quickloot_ki_silk")
    public static void kiBlastUsesTheHeldToolForDropsAndXp(GameTestHelper helper) {
        ServerPlayer attacker = TestSupport.join(helper, "ki-silk");
        var level = helper.getLevel();
        var config = QuickLootConfig.SERVER;
        TestSupport.check(config.enabled.get() && config.blockDrops.get() && config.kiBlocks.get(),
                "the test assumes the block keys default on");
        ItemStack silkPick = new ItemStack(Items.DIAMOND_PICKAXE);
        silkPick.enchant(Enchantments.SILK_TOUCH, 1);
        attacker.getInventory().items.set(attacker.getInventory().selected, silkPick);
        helper.setBlock(BlockPos.ZERO, Blocks.DIAMOND_ORE);
        long xpBefore = attacker.totalExperience;

        KiTerrainDestruction.carve(
                level, helper.absolutePos(BlockPos.ZERO), 0.0F, 1.5F, Block.UPDATE_CLIENTS, attacker);

        TestSupport.check(helper.getBlockState(BlockPos.ZERO).is(Blocks.AIR),
                "the ki blast must destroy the block");
        TestSupport.check(TestSupport.countItem(attacker, Items.DIAMOND_ORE) >= 1,
                "silk touch: the drop must be the ore block itself, not raw diamonds");
        TestSupport.check(TestSupport.countItem(attacker, Items.DIAMOND) == 0,
                "silk touch: no raw diamonds may be produced");
        TestSupport.check(attacker.totalExperience == xpBefore,
                "silk touch: the block XP must be suppressed like vanilla");
        helper.succeed();
    }

    /**
     * The mob half: a real DMZ {@code kiblast} damage source names the firing
     * player as its entity, which is the gate the ordinary kill pipeline keys
     * on - so a ki kill's loot routes through quick-loot with no seam at all.
     */
    @GameTest(template = "empty", batch = "quickloot_ki_kill")
    public static void kiblastKillRoutesThroughTheKillPipeline(GameTestHelper helper) {
        ServerPlayer killer = TestSupport.join(helper, "ki-killer");
        var level = helper.getLevel();
        var victim = helper.makeMockPlayer();
        var drops = new ArrayList<ItemEntity>();
        drops.add(itemAt(level, helper.absolutePos(BlockPos.ZERO), new ItemStack(Items.DIAMOND, 4)));
        DamageSource ki = MainDamageTypes.kiblast(level, killer, killer);

        var event = new LivingDropsEvent(
                victim, ki, drops, 0, true);
        DropEvents.handleLivingDrops(event, null);

        TestSupport.check(!event.isCanceled(), "never canceled");
        TestSupport.check(event.getDrops().isEmpty(),
                "the kiblast kill's loot must be absorbed by the pipeline");
        TestSupport.check(TestSupport.countItem(killer, Items.DIAMOND) == 4,
                "the firing player receives the killed mob's loot");
        helper.succeed();
    }

    private static ItemEntity itemAt(ServerLevel level, BlockPos absolutePos, ItemStack stack) {
        return new ItemEntity(level, absolutePos.getX() + 0.5, absolutePos.getY() + 0.5,
                absolutePos.getZ() + 0.5, stack);
    }

    /**
     * DMZ's reserve-first-hotbar-slot option keeps loot out of slot 0
     * (issues #50, #57): with the per-player flag set exactly as DMZ's config
     * sync writes it, a fill never claims the slot, but a merge into a
     * non-empty matching stack already sitting there does grow it - and a
     * non-matching stack is left alone. Clearing the flag hands slot 0 back
     * to the ordinary chain - the gate is DMZ's own persisted flag, not a
     * Quick: Loot! config key.
     */
    @GameTest(template = "empty", batch = "quickloot_ki_reserve")
    public static void reservedHotbarSlotStaysOutOfTheInsertChain(GameTestHelper helper) {
        ServerPlayer player = TestSupport.join(helper, "reserve");
        var inventory = player.getInventory();
        // Lightman's Currency's seasonal starting reward lands in the first
        // free slot on join here (32 chocolate coins), so the fixture clears
        // slot 0 to model the reserved-and-empty case.
        inventory.items.set(0, ItemStack.EMPTY);
        TestSupport.check(inventory.items.get(0).isEmpty(), "slot 0 must be clear before the assertions");
        setReserved(player, true);
        TestSupport.check(ReserveFirstHotbarSlotC2S.isReserved(player),
                "the fixture must read as reserved through DMZ's own accessor");

        var inserted = new ArrayList<ItemStack>();
        ItemStack landing = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 32), inserted);
        TestSupport.check(landing.isEmpty(), "the stack must fit in the remaining slots");
        TestSupport.check(inventory.items.get(0).isEmpty(),
                "with the reservation on, a fill must never claim slot 0");
        TestSupport.check(TestSupport.countItem(player, Items.COBBLESTONE) == 32,
                "the stack must land in the other slots");

        // A matching stack already in the reserved slot grows like any other
        // merge: the reservation stops quick loot claiming the slot, not
        // adding to a stack the player keeps there (issue #57).
        inventory.items.set(0, new ItemStack(Items.COBBLESTONE, 16));
        inserted.clear();
        landing = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 8), inserted);
        TestSupport.check(landing.isEmpty(), "the second stack must fit in slot 0");
        TestSupport.check(inventory.items.get(0).getCount() == 24,
                "with the reservation on, a merge must still grow a matching stack in slot 0");

        // A non-matching stack in the reserved slot is left alone - the
        // delegate refuses it the way vanilla merge rules would.
        inventory.items.set(0, new ItemStack(Items.STONE, 16));
        inserted.clear();
        landing = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 8), inserted);
        TestSupport.check(landing.isEmpty(), "the cobblestone must fit elsewhere");
        TestSupport.check(inventory.items.get(0).is(Items.STONE) && inventory.items.get(0).getCount() == 16,
                "with the reservation on, a non-matching stack in slot 0 must be untouched");

        // Clearing DMZ's flag hands slot 0 back to the ordinary chain.
        inventory.items.set(0, new ItemStack(Items.COBBLESTONE, 16));
        setReserved(player, false);
        inserted.clear();
        landing = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 8), inserted);
        TestSupport.check(landing.isEmpty() && inventory.items.get(0).getCount() == 24,
                "with the reservation off, the same merge must reach slot 0 again");
        helper.succeed();
    }

    /**
     * With the reservation on and every other main slot full, the whole
     * stack comes back as the remainder - slot 0 stays empty and nothing is
     * destroyed - and clearing the flag lets the same stack land in slot 0,
     * proving the remainder was the reservation's doing.
     */
    @GameTest(template = "empty", batch = "quickloot_ki_reserve")
    public static void reservedSlotSurvivesAFullInventory(GameTestHelper helper) {
        ServerPlayer player = TestSupport.join(helper, "reserve-full");
        var inventory = player.getInventory();
        for (int slot = 1; slot < inventory.items.size(); slot++) {
            inventory.items.set(slot, new ItemStack(Items.STONE, 64));
        }
        // Same join-time Lightman's Currency reward as the test above: clear
        // it so the reservation - not leftover content - decides the outcome.
        inventory.items.set(0, ItemStack.EMPTY);
        setReserved(player, true);

        var inserted = new ArrayList<ItemStack>();
        ItemStack remaining = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 10), inserted);
        TestSupport.check(remaining.getCount() == 10,
                "with slot 0 reserved and the rest full, the entire stack must come back");
        TestSupport.check(inventory.items.get(0).isEmpty(),
                "the reserved slot must stay empty even when it is the only room left");
        TestSupport.check(TestSupport.countItem(player, Items.COBBLESTONE) == 0,
                "nothing may be destroyed");
        TestSupport.check(inserted.isEmpty(), "nothing landed, so there is nothing to notify");

        setReserved(player, false);
        remaining = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 10), new ArrayList<>());
        TestSupport.check(remaining.isEmpty() && inventory.items.get(0).getCount() == 10,
                "with the reservation off, the same stack must land in slot 0");
        helper.succeed();
    }

    /**
     * Sets DMZ's reserve-first-hotbar-slot flag the way its config sync
     * ({@code ReserveFirstHotbarSlotC2S}) persists it - the exact shape the
     * packet handler writes: the boolean under the player's
     * {@code PlayerPersisted} compound, which is what
     * {@code ReserveFirstHotbarSlotC2S.isReserved} reads back.
     */
    private static void setReserved(ServerPlayer player, boolean reserved) {
        CompoundTag root = player.getPersistentData();
        CompoundTag data = root.getCompound("PlayerPersisted");
        data.putBoolean(ReserveFirstHotbarSlotC2S.PLAYER_DATA_KEY, reserved);
        root.put("PlayerPersisted", data);
    }
}
