package org.bitwisemadness.quickloot.client;

import dev.obscuria.loot_journal.api.LootJournalClientApi;
import dev.obscuria.lootjournal.LootJournalHelper;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.world.item.ItemStack;
import org.bitwisemadness.quickloot.QuickLoot;

/**
 * The only class that touches Loot Journal types. It is referenced from the
 * inserted-payload handler strictly behind
 * {@code ModList.isLoaded("loot_journal")}, so the reference never resolves
 * when the mod is absent; the handler itself only ever runs on the client.
 *
 * <p>Loot Journal's own pickup mixin only sees
 * {@code ClientboundTakeItemEntityPacket}, which never fires for direct
 * insertion (no item entity exists) - hence this payload path.</p>
 *
 * <p>Loot Journal 7.0.0 moved its packages from
 * {@code dev.obscuria.lootjournal} to {@code dev.obscuria.loot_journal} and
 * replaced {@link LootJournalHelper} with {@link LootJournalClientApi}
 * (issue #52). The two APIs live in disjoint packages, so at most one of the
 * two classes exists in any installed jar; both jars are compile classpath
 * pins (see build.gradle) and the runtime choice is made by probing presence
 * once - a call never targets a class the installed journal does not have.</p>
 */
public final class LootJournalClientIntegration {

    /**
     * Whether the installed journal exposes the 7.x client API. Probed with
     * class initialization deferred: loading alone cannot run journal code,
     * and a 6.x-only jar simply has no class of that name.
     */
    private static final boolean MODERN_API =
            hasClass("dev.obscuria.loot_journal.api.LootJournalClientApi");

    /** The pre-7.x helper, only probed when the 7.x API is absent. */
    private static final boolean LEGACY_HELPER =
            !MODERN_API && hasClass("dev.obscuria.lootjournal.LootJournalHelper");

    static {
        if (!MODERN_API && !LEGACY_HELPER) {
            // A journal build outside the known range (isLoaded is true
            // regardless of the mods.toml versionRange): degrade to silence
            // instead of a linkage error, but say so once.
            QuickLoot.LOGGER.warn(
                    "Loot Journal is present but exposes neither known pickup API"
                            + " (dev.obscuria.loot_journal.api / dev.obscuria.lootjournal);"
                            + " insert pickup notifications are disabled");
        }
    }

    private LootJournalClientIntegration() {
    }

    private static boolean hasClass(String name) {
        try {
            Class.forName(name, false, LootJournalClientIntegration.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /**
     * Mirrors a vanilla pickup. Both journal APIs run their own config,
     * allowed-item and tracking checks before firing the pickup event, giving
     * full behavioural parity with a real pickup; the experience toast does
     * the same ({@code SHOW_XP_PICKUPS}), matching what collecting an
     * {@code ExperienceOrb} would show. Since Quick: Loot! awards experience
     * directly (no orb entity exists), no vanilla packet can produce this
     * notification for us.
     *
     * <p>The client player is read here rather than passed in: this class is
     * the one place on the mod's side that may reference {@code Minecraft},
     * and it is only ever loaded when the payload actually arrives (client
     * side, Loot Journal present).</p>
     */
    public static void notifyInserted(List<ItemStack> stacks, int xp) {
        AbstractClientPlayer client = Minecraft.getInstance().player;
        if (client == null) {
            return;
        }
        for (ItemStack stack : stacks) {
            notifyItemPicked(client, stack);
        }
        if (xp > 0) {
            notifyXpPicked(client, xp);
        }
    }

    /** 7.x: {@code notifyItemPicked}; 6.x: {@code pickupItem}. No-op otherwise. */
    private static void notifyItemPicked(AbstractClientPlayer client, ItemStack stack) {
        if (MODERN_API) {
            LootJournalClientApi.notifyItemPicked(client, stack);
        } else if (LEGACY_HELPER) {
            LootJournalHelper.pickupItem(client, stack);
        }
    }

    /** 7.x: {@code notifyXpPicked}; 6.x: {@code pickupXp}. No-op otherwise. */
    private static void notifyXpPicked(AbstractClientPlayer client, int xp) {
        if (MODERN_API) {
            LootJournalClientApi.notifyXpPicked(client, xp);
        } else if (LEGACY_HELPER) {
            LootJournalHelper.pickupXp(client, xp);
        }
    }
}
