package org.bitwisemadness.quickloot.loot;

import java.util.Map;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;

/**
 * Awards experience exactly the way picking up an {@code ExperienceOrb}
 * would: mending repair first, then whatever is left to the experience bar.
 *
 * <p>Mending matters because vanilla only ever repairs from orb pickup -
 * {@code ExperienceOrb.playerTouch} runs {@code repairPlayerItems} before
 * {@code giveExperiencePoints}, and no other XP grant path does it. Quick
 * Loot absorbs the orbs this mod gates, so without this step enabling the
 * mod would silently stop mending from ever repairing off kills and mining.
 * The repair loop mirrors this loader line's {@code repairPlayerItems} call
 * for call - including its cap of {@code value * 2} durability per pass,
 * where {@code value} is the orb's original worth rather than the shrinking
 * remainder - so behaviour is identical by construction.</p>
 *
 * <p>The Loot Journal toast reports the full share, not the post-repair
 * leftover: vanilla's toast reads the orb's value from the take packet,
 * which is sent before the repair runs.</p>
 */
final class XpAwards {

    private XpAwards() {
    }

    /**
     * Awards {@code xp} to {@code player} with vanilla orb-pickup semantics.
     *
     * @return the points actually granted to the experience bar (the share
     *         minus whatever mending consumed)
     */
    static int award(ServerPlayer player, int xp) {
        int leftover = repairMending(player, xp, xp);
        if (leftover > 0) {
            player.giveExperiencePoints(leftover);
        }
        return leftover;
    }

    /**
     * Mirrors {@code ExperienceOrb.repairPlayerItems}, iteratively instead of
     * recursively. Each pass repairs one random equipped damaged mending item
     * and consumes its part of the XP; termination is guaranteed because every
     * pass either returns or reduces an item's damage by at least one (the
     * amount is capped at {@code value * 2}, and a repair smaller than two
     * durability consumes nothing yet still wears the item down).
     *
     * @param remaining the points not yet granted to the bar
     * @param value     the share's original worth, the cap basis vanilla uses
     */
    private static int repairMending(ServerPlayer player, int remaining, int value) {
        while (remaining > 0) {
            Map.Entry<EquipmentSlot, ItemStack> repairable = EnchantmentHelper.getRandomItemWith(
                    Enchantments.MENDING, player, ItemStack::isDamaged);
            if (repairable == null) {
                return remaining;
            }
            ItemStack stack = repairable.getValue();
            int repair = Math.min(value * 2, stack.getDamageValue());
            stack.setDamageValue(stack.getDamageValue() - repair);
            remaining = remaining - repair / 2;
        }
        return 0;
    }
}
