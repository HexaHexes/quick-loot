package org.bitwisemadness.quickloot.compat;

import com.dragonminez.common.network.C2S.ReserveFirstHotbarSlotC2S;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.fml.ModList;
import org.bitwisemadness.quickloot.loot.DropEvents;

/**
 * The DragonMine Z seam (issue #29): everything the ki-terrain mixin touches
 * on its way out. Callers must gate on
 * {@code ModList.isLoaded("dragonminez")} before entering, so none of this can
 * class-load when the mod is absent - the mixin itself is only registered for
 * launches that carry DragonMine Z (its config targets DMZ class names as
 * strings, so nothing resolves without it).
 *
 * <p>The mob half needs no seam at all: DMZ's ki damage sources are built
 * with the firing player as their entity ({@code MainDamageTypes.kiblast}),
 * DMZ never cancels the vanilla death-loot events, and enemy loot rides loot
 * tables - so ki kills already flow through the ordinary kill pipeline. The
 * block half is the gap: DMZ swaps block states directly with no Forge event,
 * no drops and no experience, which the mixin in
 * {@code org.bitwisemadness.quickloot.mixin.dragonminez} reports here per
 * replaced block.</p>
 */
public final class DragonMineZIntegration {

    private DragonMineZIntegration() {
    }

    /**
     * One block the ki terrain pipeline replaced, as seen by the mixin. The
     * attacker DMZ resolved for the blast is passed through; anything that is
     * not a real player leaves the block fully native (dispenser-fired or
     * owner-less projectiles have no one to insert into).
     *
     * @param alreadyDropped blocks this attack has already produced drops for,
     *                       carrying the per-attack cap
     * @return the updated cap counter the mixin keeps for the attack
     */
    public static int onKiBlockDestroyed(
            ServerLevel level, BlockPos pos, BlockState before, Entity attacker, int alreadyDropped) {
        if (!ModList.get().isLoaded("dragonminez") || !(attacker instanceof ServerPlayer player)) {
            return alreadyDropped;
        }
        return DropEvents.scoopKiBlock(level, pos, before, player, alreadyDropped);
    }

    /**
     * Whether DragonMine Z's reserve-first-hotbar-slot option is on for this
     * player (its config screen toggles the setting, which arrives through
     * {@code ReserveFirstHotbarSlotC2S} and persists per player). The
     * {@code ModList} gate runs first and short-circuits, so DMZ's class
     * never resolves when the mod is absent - the same contract as
     * {@link #onKiBlockDestroyed}. The insert chain uses it to keep loot out
     * of the slot DMZ reserves for ki attacks and strikes (issue #50).
     *
     * @param player the player the loot would be inserted for
     * @return {@code true} when slot 0 of the hotbar is reserved
     */
    public static boolean reservesFirstHotbarSlot(Player player) {
        return ModList.get().isLoaded("dragonminez") && ReserveFirstHotbarSlotC2S.isReserved(player);
    }
}
