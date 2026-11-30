package org.bitwisemadness.quickloot.gametest;

import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import org.bitwisemadness.quickloot.QuickLoot;
import org.bitwisemadness.quickloot.net.InsertedPayload;

/**
 * Shared GameTest helpers: the real-join mock player plus the small
 * assertion and inventory utilities every suite uses.
 *
 * <p>The join mirrors the ability-iss pattern: a raw {@link ServerPlayer} is
 * unusable here because party-recipient resolution reads the {@code PlayerList}
 * and notification payloads need a connection, so the player is placed through
 * the real {@code PlayerList.placeNewPlayer}. Forge validates no channels on
 * send, so the embedded connection accepts every payload a staged mod pushes
 * during login and our own notification payloads during the tests; each
 * join registers its channel here so {@link #drainInserted} can read the
 * outbound queue back.</p>
 */
final class TestSupport {

    /** Our notification channel, the only payload {@link #drainInserted} takes. */
    private static final ResourceLocation INSERTED =
            new ResourceLocation(QuickLoot.MOD_ID, "inserted");

    /**
     * The embedded outbound queue per joined player, keyed by profile id.
     * {@code ServerGamePacketListenerImpl} keeps its {@code Connection} private
     * on Forge with no accessor, so the join records the channel it built
     * instead of digging the connection back out of the player.
     */
    private static final Map<UUID, EmbeddedChannel> CHANNELS = new HashMap<>();

    private static final AtomicInteger PLAYER_IDS = new AtomicInteger();

    private TestSupport() {
    }

    /**
     * A real, connected ServerPlayer: constructed raw, then joined through the
     * real {@code placeNewPlayer} so the connection (payload sends) and the
     * PlayerList entry (party lookups) both exist. A failure during placement
     * surfaces with the offending message; a failure after placement recovers
     * the already-placed player, which the join path has otherwise completed.
     */
    static ServerPlayer join(GameTestHelper helper, String name) {
        var server = helper.getLevel().getServer();
        // Mock profile names feed real payload codecs (FTB team names are
        // username-limited to 16), so the generated name must stay within it.
        String unique = name + PLAYER_IDS.incrementAndGet();
        if (unique.length() > 16) {
            unique = unique.substring(0, 16);
        }
        var profile = new GameProfile(UUID.randomUUID(), unique);
        var player = new ServerPlayer(server, helper.getLevel(), profile);

        var embedded = new EmbeddedChannel();
        embedded.pipeline().addFirst(new ChannelInboundHandlerAdapter());
        CHANNELS.put(profile.getId(), embedded);
        var connection = new Connection(PacketFlow.SERVERBOUND);
        try {
            connection.channelActive(embedded.pipeline().firstContext());
        } catch (Exception ignored) {
            // Best effort - the placement fallback below covers a partial join.
        }

        try {
            server.getPlayerList().placeNewPlayer(connection, player);
        } catch (RuntimeException joinNoise) {
            QuickLoot.LOGGER.warn("GameTest join aborted ({}), recovering placed player", joinNoise.getMessage());
            for (var placed : server.getPlayerList().getPlayers()) {
                if (placed.getUUID().equals(profile.getId())) {
                    return placed;
                }
            }
            throw new GameTestAssertException("placeNewPlayer failed before placement: " + joinNoise);
        }
        return player;
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /** Total count of {@code item} across the 36 main inventory slots. */
    static int countItem(ServerPlayer player, Item item) {
        int total = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = player.getInventory().items.get(slot);
            if (stack.is(item)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    /**
     * Every {@code quick_loot:inserted} payload the mock connection has queued
     * since the last call, draining the outbound queue on the way. The wire
     * shape is the channel name, the message discriminator byte and the
     * payload's own encoding, so each matching packet is decoded from a heap
     * copy of its internal buffer. Lets a test assert on the exact toast
     * content a code path sent, not just that a send did not throw.
     */
    static List<InsertedPayload> drainInserted(ServerPlayer player) {
        var channel = CHANNELS.get(player.getUUID());
        if (channel == null) {
            throw new GameTestAssertException(
                    "no embedded channel for " + player.getGameProfile().getName());
        }
        List<InsertedPayload> found = new ArrayList<>();
        Object message;
        while ((message = channel.readOutbound()) != null) {
            if (message instanceof ClientboundCustomPayloadPacket packet
                    && INSERTED.equals(packet.getName())) {
                FriendlyByteBuf data = packet.getInternalData();
                if (data == null) {
                    continue;
                }
                // Message discriminator: id 0 is InsertedPayload, the channel's
                // only message, so anything else is a future message this
                // drain must not misdecode as ours.
                if (data.readUnsignedByte() != 0) {
                    continue;
                }
                found.add(InsertedPayload.decode(data));
            }
        }
        return found;
    }

    /**
     * Posts the synthetic server-tick end the flush handlers listen for:
     * pendings recorded during a test (break claims, wallet baselines) resolve
     * without waiting for the server's own next tick, so a test can flush and
     * assert in the same call stack.
     */
    static void endServerTick(MinecraftServer server) {
        MinecraftForge.EVENT_BUS.post(new TickEvent.ServerTickEvent(
                TickEvent.Phase.END, () -> true, server));
    }

    /** Entities of one type near the structure origin - for "no orb spawned" style assertions. */
    static <T extends Entity> List<T> entitiesNear(GameTestHelper helper, Class<T> type) {
        return helper.getLevel().getEntitiesOfClass(type, around(helper, BlockPos.ZERO, 4.0));
    }

    /** A structure-relative position converted to world space, inflated. */
    static AABB around(GameTestHelper helper, BlockPos relativePos, double radius) {
        return new AABB(helper.absolutePos(relativePos)).inflate(radius);
    }
}
