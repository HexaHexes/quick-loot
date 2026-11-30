package org.bitwisemadness.quickloot.net;

import java.util.List;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.PacketDistributor;
import org.bitwisemadness.quickloot.client.LootJournalClientIntegration;
import org.bitwisemadness.quickloot.config.QuickLootConfig;

/**
 * Queues inserted-stack pickup notifications to the player's client and owns
 * the inbound handler for them.
 */
public final class InsertNotifier {

    private InsertNotifier() {
    }

    /**
     * Server: one notification for everything that landed in this insert run -
     * inserted stacks and directly-awarded experience points together.
     *
     * <p>Sent unconditionally: Forge has no send-time channel validation, and a
     * client without the channel simply never receives this (see
     * {@link Payloads}).</p>
     */
    public static void send(ServerPlayer player, List<ItemStack> stacks, int xp) {
        if ((stacks.isEmpty() && xp <= 0) || !QuickLootConfig.SERVER.lootJournalNotify.get()) {
            return;
        }
        Payloads.CHANNEL.send(
                PacketDistributor.PLAYER.with(() -> player),
                new InsertedPayload(List.copyOf(stacks), xp));
    }

    /** Server: stacks-only notification (no experience involved). */
    public static void send(ServerPlayer player, List<ItemStack> stacks) {
        send(player, stacks, 0);
    }

    /**
     * Clientbound handler, invoked on the client main thread by the channel's
     * {@code consumerMainThread} wrapper (the context argument is that
     * wrapper's; the client player is fetched on the client side, where it
     * exists). The Loot Journal class reference lives in an invokestatic that
     * resolves only when this method first executes - on the client - and the
     * {@code isLoaded} gate short-circuits before it when the mod is absent.
     */
    public static void handle(InsertedPayload payload, Supplier<NetworkEvent.Context> context) {
        if (ModList.get().isLoaded("loot_journal")) {
            LootJournalClientIntegration.notifyInserted(payload.stacks(), payload.xp());
        }
    }
}
