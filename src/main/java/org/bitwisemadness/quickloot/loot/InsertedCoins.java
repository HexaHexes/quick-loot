package org.bitwisemadness.quickloot.loot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.world.item.ItemStack;

/**
 * The per-player ledger of coin stacks the wallet stage actually credited
 * (issue #69). The observer's value delta decides <em>whether</em> a toast
 * fires; this ledger decides <em>what</em> it shows - the exact stacks that
 * entered the wallet, in their own chains, so a Dokuro or Pol pickup never
 * reports as Zeni because Zeni happened to sit in the wallet's first coin
 * slot.
 *
 * <p>Records are consumed once by {@link WalletCoinObserver#capture} and
 * cleared on every re-baseline, logout and config gate - the same
 * no-backlog discipline as the value baselines, so a stale record can never
 * toast later. Package-private: both ends live in this package, and the
 * GameTests observe the result through {@code capture}, never the ledger
 * itself.</p>
 */
final class InsertedCoins {

    /** Player -> stacks credited since the last drain. */
    private static final Map<UUID, List<ItemStack>> PENDING = new HashMap<>();

    private InsertedCoins() {
    }

    /** Records one wallet-routed stack (copied - callers own their stack). */
    static void record(UUID player, ItemStack entered) {
        if (entered == null || entered.isEmpty()) {
            return;
        }
        PENDING.computeIfAbsent(player, key -> new ArrayList<>()).add(entered.copy());
    }

    /** The recorded stacks, consumed in one drain; empty when nothing is owed. */
    static List<ItemStack> drain(UUID player) {
        List<ItemStack> stacks = PENDING.remove(player);
        return stacks == null ? List.of() : stacks;
    }

    /** Drops one player's record - re-baseline, logout, gate. */
    static void clear(UUID player) {
        PENDING.remove(player);
    }

    /** Drops every record - the config gate, mirroring the baseline clear. */
    static void clearAll() {
        PENDING.clear();
    }
}
