package org.bitwisemadness.quickloot.net;

import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import org.bitwisemadness.quickloot.QuickLoot;

/**
 * Owns the mod's play-phase {@link SimpleChannel}. Forge has no
 * {@code RegisterPayloadHandlersEvent}, so the channel is created and its one
 * clientbound message registered from the mod constructor (see
 * {@link QuickLoot#QuickLoot}) - construction is also when the handshake starts
 * advertising the channel to the other side.
 *
 * <p>The channel is optional in both directions: {@code acceptMissingOr}
 * accepts a peer that does not offer it at all, so a client without this mod
 * still connects. Gameplay is entirely server-side, and our clientbound
 * payloads are only ever delivered to clients that negotiated the channel; the
 * cost is that clients without the mod get no Loot Journal toast - the insert
 * itself is unaffected. Forge routes an unknown channel to a vanilla
 * {@code warn} on the receiving side, never a disconnect, so there is nothing
 * to guard on send either: {@link InsertNotifier} sends unconditionally, exactly
 * like a plain {@code player.connection.send} would.</p>
 *
 * <p>The protocol version string stays {@code "1"} until a payload change that
 * older and newer ends could not understand; bumping it would make mixed
 * versions refuse each other instead of failing on the wire.</p>
 */
public final class Payloads {

    /** Wire protocol version; bump only for a breaking payload change. */
    private static final String PROTOCOL = "1";

    /**
     * The channel, created on first use - which is the mod constructor on both
     * physical sides, never later than the handshake that advertises it.
     */
    public static final SimpleChannel CHANNEL = NetworkRegistry.ChannelBuilder
            .named(new ResourceLocation(QuickLoot.MOD_ID, "inserted"))
            .networkProtocolVersion(() -> PROTOCOL)
            .clientAcceptedVersions(NetworkRegistry.acceptMissingOr(PROTOCOL::equals))
            .serverAcceptedVersions(NetworkRegistry.acceptMissingOr(PROTOCOL::equals))
            .simpleChannel();

    private Payloads() {
    }

    /** Registers the clientbound payload. Called from the mod constructor. */
    public static void register() {
        CHANNEL.messageBuilder(InsertedPayload.class, 0)
                .encoder(InsertedPayload::encode)
                .decoder(InsertedPayload::decode)
                // consumerMainThread enqueues onto the client thread and marks
                // the packet handled; the body therefore only ever runs there.
                .consumerMainThread(InsertNotifier::handle)
                .add();
    }
}
