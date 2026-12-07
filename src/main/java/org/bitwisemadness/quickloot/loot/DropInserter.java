package org.bitwisemadness.quickloot.loot;

import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.items.wrapper.PlayerMainInvWrapper;
import org.bitwisemadness.quickloot.compat.BackpackIntegration;
import org.bitwisemadness.quickloot.compat.DragonMineZIntegration;
import org.bitwisemadness.quickloot.compat.LightmansCurrencyIntegration;
import org.bitwisemadness.quickloot.config.QuickLootConfig;

/**
 * The single insertion chain every Quick: Loot! path flows through: the wallet
 * for Lightman's Currency coins, then the pickup-response chain of carried
 * Sophisticated Backpacks (their pickup and magnet upgrades claim what their
 * rules allow), then an offhand that already holds a matching stack (issue
 * #35), then the 36 main inventory slots (merge into existing stacks first,
 * then empty slots - pickup semantics) - minus DragonMine Z's reserved first
 * hotbar slot while that per-player option is on (issue #50). Whatever
 * remains is returned for the caller to leave in the world; nothing is ever
 * destroyed.
 */
public final class DropInserter {

    private DropInserter() {
    }

    /**
     * Inserts {@code stack} for {@code player} and returns the uninserted
     * remainder (empty when everything landed).
     *
     * <p>Wallet first: Lightman's Currency coin stacks are credited to the
     * player's equipped wallet before any inventory work (issue #4,
     * {@code coinsToWallet}), so the baseline below counts only what reaches
     * inventories - the routed portion is toasted by
     * {@link WalletCoinObserver}, never here, which keeps wallet toasts to
     * exactly one sender. What the wallet stage actually takes is recorded in
     * {@link InsertedCoins} so that toast names the entered stacks in their
     * own chains instead of re-deriving a denomination from the wallet's
     * first coin slot (issue #69).</p>
     *
     * <p>Backpack second (issue #7): before the inventory sees anything, the
     * stack runs through each carried backpack's pickup-response chain - the
     * same path Sophisticated Backpacks runs when the player walks over an
     * item - so a Pickup, Advanced Pickup, Magnet or Advanced Magnet upgrade
     * decides what its backpack claims, and a backpack without one of those
     * upgrades claims nothing. What leaves our hands, backpack claims and
     * inventory inserts together, is appended to {@code insertedOut} as a
     * single stack for pickup notification - one entry per call.</p>
     *
     * <p>Offhand third (issue #35): an offhand that already holds a matching
     * stack is a merge target before the main inventory - the player is
     * deliberately carrying that item - while an empty or non-matching
     * offhand is never touched. Whatever the offhand cannot take continues
     * into the main slots, and the single {@code insertedOut} entry still
     * covers the whole call.</p>
     */
    public static ItemStack insert(ServerPlayer player, ItemStack stack, List<ItemStack> insertedOut) {
        if (stack.isEmpty()) {
            return stack;
        }
        ItemStack walletSource = stack.copy();
        stack = routeToWallet(player, stack);
        int routed = walletSource.getCount() - stack.getCount();
        if (routed > 0) {
            walletSource.setCount(routed);
            InsertedCoins.record(player.getUUID(), walletSource);
        }
        if (stack.isEmpty()) {
            return ItemStack.EMPTY;
        }
        int original = stack.getCount();
        ItemStack inserted = stack.copy();

        stack = routeToBackpacks(player, stack);
        stack = routeToOffhand(player, stack);
        ItemStack remaining = stack.isEmpty()
                ? ItemStack.EMPTY
                : insertMainInventory(player, stack.copy());
        if (remaining.getCount() < original) {
            inserted.setCount(original - remaining.getCount());
            insertedOut.add(inserted);
        }
        return remaining;
    }

    /**
     * The wallet stage: routes an accepted coin stack into the equipped wallet
     * and returns what is left for the chain. Everything else (and every
     * stack, when {@code coinsToWallet} is off or Lightman's Currency is
     * absent) passes through untouched.
     */
    private static ItemStack routeToWallet(ServerPlayer player, ItemStack stack) {
        if (!QuickLootConfig.SERVER.coinsToWallet.get()
                || !ModList.get().isLoaded("lightmanscurrency")) {
            return stack;
        }
        return LightmansCurrencyIntegration.insertCoins(player, stack);
    }

    /**
     * The backpack stage (issue #7): each carried backpack gets the stack
     * through Sophisticated Backpacks' own pickup-response chain before the
     * inventory. Only a Pickup, Advanced Pickup, Magnet or Advanced Magnet
     * upgrade claims anything, with its filter and settings deciding; a
     * backpack without one of those upgrades passes the stack through. With
     * {@code useBackpacks} off or Sophisticated Backpacks absent, every stack
     * passes through untouched.
     */
    private static ItemStack routeToBackpacks(ServerPlayer player, ItemStack stack) {
        if (!QuickLootConfig.SERVER.useBackpacks.get()
                || !ModList.get().isLoaded("sophisticatedbackpacks")) {
            return stack;
        }
        return BackpackIntegration.runPickupChain(player, stack);
    }

    /**
     * The offhand stage (issue #35): an offhand that already holds a stack
     * matching the incoming one is a merge target before the main inventory -
     * the player is deliberately carrying that item - and is filled to its
     * maximum like any other merge. An empty or non-matching offhand is never
     * touched (a fresh stack never lands in an empty offhand); whatever the
     * offhand cannot take continues down the chain. The live offhand stack is
     * grown in place, so no slot write-back is needed.
     */
    private static ItemStack routeToOffhand(ServerPlayer player, ItemStack stack) {
        ItemStack offhand = player.getOffhandItem();
        if (offhand.isEmpty() || !ItemStack.isSameItemSameTags(offhand, stack)) {
            return stack;
        }
        int space = offhand.getMaxStackSize() - offhand.getCount();
        if (space <= 0) {
            return stack;
        }
        int moved = Math.min(space, stack.getCount());
        offhand.grow(moved);
        stack.shrink(moved);
        return stack;
    }

    /**
     * The main-slot stage: all 36 main slots through the usual merge-then-fill
     * order - unless DragonMine Z's reserve-first-hotbar-slot option is on for
     * this player, in which case slot 0 becomes merge-only (issue #57): quick
     * loot may grow a non-empty matching stack already sitting there, but an
     * empty slot 0 is never claimed, because the reservation exists to keep
     * that slot free for ki attacks and strikes (issue #50). A non-matching
     * stack is untouched, exactly as vanilla merge rules would leave it.
     * Whatever the visible slots cannot take comes back as the remainder,
     * exactly as before - nothing is destroyed.
     */
    private static ItemStack insertMainInventory(ServerPlayer player, ItemStack stack) {
        PlayerMainInvWrapper inventory = new PlayerMainInvWrapper(player.getInventory());
        if (DragonMineZIntegration.reservesFirstHotbarSlot(player)) {
            return ItemHandlerHelper.insertItemStacked(new ReservedSlotWrapper(inventory), stack, false);
        }
        return ItemHandlerHelper.insertItemStacked(inventory, stack, false);
    }

    /**
     * The main inventory with a merge-only first slot: the view keeps all 36
     * slots, but slot 0 refuses to be filled - an empty reserved slot stays
     * free (issue #50) - while a non-empty stack already sitting there takes
     * a normal merge through the delegate, matching vanilla pickup rules
     * (issue #57). A non-matching stack is refused by the delegate as usual.
     * Extraction from slot 0 stays blocked, as before. Only constructed when
     * DMZ's reservation is on for the inserting player.
     */
    private static final class ReservedSlotWrapper implements IItemHandler {

        private final PlayerMainInvWrapper delegate;

        private ReservedSlotWrapper(PlayerMainInvWrapper delegate) {
            this.delegate = delegate;
        }

        @Override
        public int getSlots() {
            return delegate.getSlots();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return delegate.getStackInSlot(slot);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (slot == 0 && delegate.getStackInSlot(0).isEmpty()) {
                return stack;
            }
            return delegate.insertItem(slot, stack, simulate);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            if (slot == 0) {
                return ItemStack.EMPTY;
            }
            return delegate.extractItem(slot, amount, simulate);
        }

        @Override
        public int getSlotLimit(int slot) {
            return delegate.getSlotLimit(slot);
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            if (slot == 0) {
                return !delegate.getStackInSlot(0).isEmpty();
            }
            return delegate.isItemValid(slot, stack);
        }
    }
}
