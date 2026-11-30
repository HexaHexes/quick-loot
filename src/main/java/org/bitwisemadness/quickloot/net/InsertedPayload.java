package org.bitwisemadness.quickloot.net;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.item.ItemStack;

/**
 * Server to client: the stacks Quick: Loot! inserted for this player (and/or the
 * experience points it awarded directly), so Loot Journal can raise the same
 * pickup notification a real pickup or orb collection would.
 *
 * <p>Forge 1.20.1 has no {@code StreamCodec}: the record is written and read
 * by hand, which is exactly what {@link Payloads} wires into its
 * {@code SimpleChannel} encoder/decoder pair. The layout is a varint count,
 * that many vanilla item stacks, then the experience total - the same shape
 * NeoForge's composite codec produced on the 1.21.1 line.</p>
 *
 * @param stacks the stacks that landed in this player's inventories
 * @param xp experience points awarded directly to this player (0 when none)
 */
public record InsertedPayload(List<ItemStack> stacks, int xp) {

    /** Writes the payload: varint count, the stacks, then the experience. */
    public void encode(FriendlyByteBuf buffer) {
        buffer.writeVarInt(stacks.size());
        for (ItemStack stack : stacks) {
            buffer.writeItem(stack);
        }
        buffer.writeVarInt(xp);
    }

    /** Reads what {@link #encode} wrote; the count is bounded by the buffer. */
    public static InsertedPayload decode(FriendlyByteBuf buffer) {
        int count = buffer.readVarInt();
        // Every stack costs at least two bytes on the wire, so a count larger
        // than the remaining buffer is corrupt rather than merely large.
        if (count < 0 || count > buffer.readableBytes()) {
            throw new IllegalArgumentException("Corrupt inserted payload: " + count + " stacks");
        }
        List<ItemStack> stacks = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            stacks.add(buffer.readItem());
        }
        return new InsertedPayload(List.copyOf(stacks), buffer.readVarInt());
    }
}
