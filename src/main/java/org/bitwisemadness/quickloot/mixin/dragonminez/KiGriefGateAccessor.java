package org.bitwisemadness.quickloot.mixin.dragonminez;

import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Reads the attacker DMZ keeps inside its ki-grief gate (issue #29): the gate
 * is built from the projectile's owner, so {@code source} is the player the
 * blast belongs to - the identity every quick-loot insertion needs. Read-only;
 * string target so nothing resolves when DragonMine Z is absent.
 */
@Mixin(targets = "com.dragonminez.common.init.MainGameRules$KiGriefGate")
public interface KiGriefGateAccessor {

    @Accessor("source")
    Entity quickloot$source();
}
