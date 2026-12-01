package org.bitwisemadness.quickloot.mixin.dragonminez;

import com.dragonminez.common.init.MainGameRules;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the ki-grief gate field of one terrain-destruction job (issue #29)
 * so the redirect mixin can reach the attacker the job was created with. Job
 * is a private inner class of {@code KiTerrainDestruction}, hence the string
 * target; applied only alongside DragonMine Z.
 */
@Mixin(targets = "com.dragonminez.common.combat.util.KiTerrainDestruction$Job")
public interface KiTerrainJobAccessor {

    @Accessor("gate")
    MainGameRules.KiGriefGate quickloot$gate();
}
