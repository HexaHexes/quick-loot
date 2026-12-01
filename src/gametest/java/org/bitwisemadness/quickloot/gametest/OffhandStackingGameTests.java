package org.bitwisemadness.quickloot.gametest;

import java.util.ArrayList;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import org.bitwisemadness.quickloot.QuickLoot;
import org.bitwisemadness.quickloot.loot.DropInserter;

/**
 * GameTests for the offhand merge stage (issue #35): an offhand that already
 * holds a matching stack receives the insert before the main inventory, an
 * empty or non-matching offhand is never touched, and a nearly-full offhand
 * caps out with the remainder continuing into the main slots. The offhand
 * preference only ever decides between the offhand and the plain main slots -
 * the wallet and backpack stages are untouched here.
 */
@GameTestHolder(QuickLoot.MOD_ID)
@PrefixGameTestTemplate(false)
public final class OffhandStackingGameTests {

    private OffhandStackingGameTests() {
    }

    /** A matching offhand stack receives the whole insert; the main inventory stays untouched. */
    @GameTest(template = "empty")
    public static void matchingOffhandReceivesTheInsert(GameTestHelper helper) {
        ServerPlayer player = TestSupport.join(helper, "offhand-match");
        player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.COBBLESTONE, 5));
        var inserted = new ArrayList<ItemStack>();
        var remainder = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 10), inserted);

        TestSupport.check(remainder.isEmpty(), "the offhand must take the whole stack");
        TestSupport.check(player.getOffhandItem().getCount() == 15,
                "the matching offhand stack must grow by the insert");
        TestSupport.check(TestSupport.countItem(player, Items.COBBLESTONE) == 0,
                "nothing may reach the main inventory while the offhand matches");
        TestSupport.check(inserted.size() == 1 && inserted.get(0).getCount() == 10,
                "the notification must report the inserted stack once");
        helper.succeed();
    }

    /** A non-matching offhand is skipped: the insert lands in the main inventory. */
    @GameTest(template = "empty")
    public static void nonMatchingOffhandIsSkipped(GameTestHelper helper) {
        ServerPlayer player = TestSupport.join(helper, "offhand-skip");
        player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.GOLD_INGOT, 5));
        var remainder = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 3), new ArrayList<>());

        TestSupport.check(remainder.isEmpty(), "the main inventory must take the stack");
        TestSupport.check(player.getOffhandItem().getCount() == 5
                        && player.getOffhandItem().is(Items.GOLD_INGOT),
                "a non-matching offhand must stay untouched");
        TestSupport.check(TestSupport.countItem(player, Items.COBBLESTONE) == 3,
                "the insert must land in the main inventory");
        helper.succeed();
    }

    /** An empty offhand is never populated from an insert. */
    @GameTest(template = "empty")
    public static void emptyOffhandStaysEmpty(GameTestHelper helper) {
        ServerPlayer player = TestSupport.join(helper, "offhand-empty");
        var remainder = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 3), new ArrayList<>());

        TestSupport.check(remainder.isEmpty(), "the main inventory must take the stack");
        TestSupport.check(player.getOffhandItem().isEmpty(),
                "a fresh stack must never land in an empty offhand");
        TestSupport.check(TestSupport.countItem(player, Items.COBBLESTONE) == 3,
                "the insert must land in the main inventory");
        helper.succeed();
    }

    /** A nearly-full offhand caps out and the remainder continues into the main slots. */
    @GameTest(template = "empty")
    public static void nearlyFullOffhandSplitsRemainder(GameTestHelper helper) {
        ServerPlayer player = TestSupport.join(helper, "offhand-split");
        player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.COBBLESTONE, 60));
        var remainder = DropInserter.insert(player, new ItemStack(Items.COBBLESTONE, 10), new ArrayList<>());

        TestSupport.check(remainder.isEmpty(), "the offhand plus main inventory must absorb the stack");
        TestSupport.check(player.getOffhandItem().getCount() == 64,
                "the offhand must cap at its maximum stack size");
        TestSupport.check(TestSupport.countItem(player, Items.COBBLESTONE) == 6,
                "the remainder must continue into the main inventory");
        helper.succeed();
    }
}
