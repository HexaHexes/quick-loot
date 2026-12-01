package org.bitwisemadness.quickloot.mixin.dragonminez;

import com.dragonminez.common.init.MainGameRules;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import org.bitwisemadness.quickloot.compat.DragonMineZIntegration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The one hook quick-loot needs in DragonMine Z (issue #29): the terrain job's
 * single {@code Level.setBlock} call is where a ki blast actually replaces a
 * block, and nothing Forge-side fires around it. The redirect reads the
 * pre-swap state, lets DMZ do its replacement untouched, and then reports the
 * replaced block - attacker, position, what was there - to the adapter, which
 * produces and claims the drops and experience exactly like a player break's
 * record-then-spawn ordering.
 *
 * <p>The per-attack drop cap rides on this mixin as a field: one job is one
 * blast's destruction pass, so the budget naturally resets between attacks.
 * Applied only alongside DragonMine Z (string target: Job is private).</p>
 */
@Mixin(targets = "com.dragonminez.common.combat.util.KiTerrainDestruction$Job")
public abstract class KiTerrainJobMixin {

    @Unique
    private int quickloot$kiDrops;

    @Redirect(
            method = "visitSection",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z"))
    private boolean quickloot$claimKiBlock(
            ServerLevel level, BlockPos pos, BlockState replacement, int flags) {
        // The cursor is reused across iterations; snapshot before the swap so
        // the pre-destruction state and position survive the call.
        BlockPos at = pos.immutable();
        BlockState before = level.getBlockState(at);
        boolean replaced = level.setBlock(pos, replacement, flags);
        if (replaced) {
            MainGameRules.KiGriefGate gate =
                    ((KiTerrainJobAccessor) this).quickloot$gate();
            Entity attacker = ((KiGriefGateAccessor) (Object) gate).quickloot$source();
            this.quickloot$kiDrops = DragonMineZIntegration.onKiBlockDestroyed(
                    level, at, before, attacker, this.quickloot$kiDrops);
        }
        return replaced;
    }
}
