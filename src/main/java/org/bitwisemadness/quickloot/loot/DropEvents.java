package org.bitwisemadness.quickloot.loot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.living.LivingExperienceDropEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.bitwisemadness.quickloot.QuickLoot;
import org.bitwisemadness.quickloot.compat.LightmansCurrencyIntegration;
import org.bitwisemadness.quickloot.config.QuickLootConfig;
import org.bitwisemadness.quickloot.net.InsertNotifier;
import org.bitwisemadness.quickloot.party.PartyAmount;
import org.bitwisemadness.quickloot.party.PartyBridge;
import org.bitwisemadness.quickloot.party.PartyBridgeRegistry;
import org.bitwisemadness.quickloot.party.PartyLootRules;
import org.bitwisemadness.quickloot.party.PartyRotation;
import org.bitwisemadness.quickloot.party.PartyRule;
import org.bitwisemadness.quickloot.party.PartySettingOverrides;
import org.bitwisemadness.quickloot.party.ResolvedParty;

/**
 * Drop events: kill loot mutates the live drop collections and amounts, never
 * cancels them; block loot rides {@code BlockDropsEvent} while a break's
 * extra products are claimed from the world as they join it.
 *
 * <p>Kill items are taken by removing absorbed {@link ItemEntity}s (or
 * shrinking a partial one via {@code setItem}), kill experience by awarding
 * the event's points directly to the recipients and mutating the amount to 0,
 * so {@code ExperienceOrb.award(..., 0)} / {@code popExperience} become no-ops
 * while {@code spawnAfterBreak} and every other vanilla side effect stay
 * intact. Neither kill event is ever canceled.</p>
 *
 * <p>The break's own drops and experience arrive fully formed in
 * {@code BlockDropsEvent} and are taken there (issue #13's two halves), but a
 * break's <em>extra</em> products do not: other mods pop them from their own
 * break listeners - Apotheosis' Boon of the Earth rolls its ore from a
 * LOW-priority listener through {@code Block.popResource} (issue #31) - and
 * they reach the world as ordinary entity joins. A {@link PendingBreak}
 * recorded while {@code BlockEvent.BreakEvent} fires, at
 * {@link EventPriority#HIGHEST} so it exists ahead of every listener, claims
 * those joins at the break's spot within the same tick; the main drops never
 * reach it because {@code BlockDropsEvent} absorbs them before they spawn,
 * so the two paths cannot double-claim. The Loot Journal toast for a pending
 * break waits for that tick's {@link ServerTickEvent} end, once everything
 * the break spawned has been claimed.</p>
 *
 * <p>Experience rides the same party recipients, amount matrix and Loot
 * Journal notification as the items beside it (via {@code pickupXp}, since no
 * orb entity exists to trigger one), but its switches are its own (issue
 * #13): {@code enabled} + {@code mobExperience} for kills and {@code enabled}
 * + {@code blockExperience} for mining, each independent of the item keys, so
 * either axis can run vanilla while the other inserts. Block drops and block
 * experience are never party-shared - the breaker keeps them.</p>
 *
 * <p>Within one kill the party distribution is resolved exactly once: in
 * {@code dropAllDeathLoot} the experience event fires immediately before the
 * drops event, and the ender dragon additionally re-fires the experience
 * event on a timer throughout its 200-tick death animation - so whichever
 * handler runs first resolves the plan (advancing round robin at most once)
 * and the rest reuse it via {@link #distributionFor}.</p>
 */
@EventBusSubscriber(modid = QuickLoot.MOD_ID)
public final class DropEvents {

    /**
     * The distributions already resolved for kills in flight, keyed weakly by
     * the killed entity. Whichever of the experience/drops handlers runs first
     * resolves the plan (advancing round robin at most once) and records it;
     * every later handler for the same kill reuses it instead of advancing
     * again. Keying by entity rather than a single slot keeps the ender
     * dragon's repeated experience drips on one plan even when another kill
     * interleaves with its long death animation. Entries vanish with the dead
     * entity, so nothing is retained. Server-thread only (events and GameTests
     * both run there); entity keys use identity semantics.
     */
    private static final Map<LivingEntity, ResolvedKill> RESOLVED_KILLS = new WeakHashMap<>();

    private record ResolvedKill(UUID killer, Distribution distribution) {
    }

    /**
     * Corpse interactions awaiting this tick's harvest spawns, keyed weakly by
     * the interacted entity so the entry dies with the corpse (issue #23).
     * Written entries carry their tick; a stale tick can never absorb, and the
     * sweep on the next write bounds the map without a tick handler.
     */
    private static final Map<Entity, PendingHarvest> PENDING_HARVESTS = new WeakHashMap<>();

    private record PendingHarvest(ServerPlayer player, long time) {
    }

    /**
     * Set while a harvest distribution runs: its overflow spawns re-enter this
     * handler in the same call stack and must pass through to the world as the
     * ground fallback they are, never be re-absorbed.
     */
    private static boolean scooping;

    /**
     * Breaks awaiting their extra products, newest last. NeoForge fires
     * {@code BlockEvent.BreakEvent} before the break's own drops (which
     * {@code BlockDropsEvent} later hands over fully formed), but products
     * other mods pop from their own listeners join the world as entity joins
     * in the same call stack - so each pending holds the claim the join
     * handler spends: which halves of the break are enabled, the
     * notifications the insertions accumulate, and the experience awarded so
     * far. Flushed in full at every server-tick end, so at most one tick of
     * breaks is ever retained.
     */
    private static final List<PendingBreak> PENDING_BREAKS = new ArrayList<>();

    /**
     * One recorded break: the breaker to insert into, the dimension and
     * position its extra products spawn at, the game tick it ran on (so only
     * that tick's spawns at that spot can ever claim it), and the two
     * independently gated halves (issue #13). Notifications and experience
     * grow as the break's joins are claimed and are read once at the flush.
     */
    private static final class PendingBreak {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos pos;
        private final long gameTime;
        private final boolean insertItems;
        private final boolean awardXp;
        private final List<ItemStack> notifications = new ArrayList<>();
        private int xp;

        PendingBreak(
                ServerPlayer player,
                ServerLevel level,
                BlockPos pos,
                long gameTime,
                boolean insertItems,
                boolean awardXp) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.gameTime = gameTime;
            this.insertItems = insertItems;
            this.awardXp = awardXp;
        }
    }

    private DropEvents() {
    }

    @SubscribeEvent
    public static void onLivingDrops(LivingDropsEvent event) {
        handleLivingDrops(event, PartyBridgeRegistry.current());
    }

    /**
     * Kill-loot insertion with optional party distribution. The bridge overload
     * is the seam GameTests use to exercise distribution with a fake party
     * source; production calls it through {@link #onLivingDrops}.
     */
    public static void handleLivingDrops(LivingDropsEvent event, PartyBridge bridge) {
        QuickLootConfig.Server config = QuickLootConfig.SERVER;
        if (!config.enabled.get() || !config.mobDrops.get()) {
            return;
        }
        if (!(event.getSource().getEntity() instanceof ServerPlayer killer)) {
            return;
        }
        if (!(event.getEntity().level() instanceof ServerLevel level)) {
            return;
        }
        // Resolved before the emptiness check so every player kill advances
        // round robin exactly once, whether or not this kill had items.
        Distribution distribution = distributionFor(event.getEntity(), killer, level, bridge);

        // Lightman's Currency spawns mob coins as world entities before this
        // event fires (issue #11), so they are never in the drops list: scoop
        // up this tick's coins at the victim into the same distribution.
        List<ItemEntity> externalCoins = collectFreshCoins(level, event.getEntity());

        List<ItemEntity> drops = new ArrayList<>(event.getDrops());
        if (drops.isEmpty() && externalCoins.isEmpty()) {
            return;
        }

        PartyAmount amount = distribution.amount();
        Map<UUID, List<ItemStack>> notifications = new LinkedHashMap<>();
        for (UUID id : distribution.recipients()) {
            notifications.put(id, new ArrayList<>());
        }

        List<ItemEntity> absorbed = new ArrayList<>();
        for (ItemEntity entity : drops) {
            ItemStack leftover = distributeStack(
                    distribution, level, amount, notifications, entity.position(), entity.getItem());
            if (leftover.isEmpty()) {
                absorbed.add(entity);
            } else if (leftover.getCount() != entity.getItem().getCount()) {
                entity.setItem(leftover);
            }
        }
        event.getDrops().removeAll(absorbed);

        // External coins already exist, so their lifecycle inverts the event
        // list: discard when fully credited, update in place for a remainder.
        // Never re-listed, so a later event cancellation cannot lose them.
        for (ItemEntity entity : externalCoins) {
            ItemStack leftover = distributeStack(
                    distribution, level, amount, notifications, entity.position(), entity.getItem());
            if (leftover.isEmpty()) {
                entity.discard();
            } else if (leftover.getCount() != entity.getItem().getCount()) {
                entity.setItem(leftover);
            }
        }

        notifications.forEach((id, stacks) -> {
            ServerPlayer recipient = level.getServer().getPlayerList().getPlayer(id);
            if (recipient != null) {
                InsertNotifier.send(recipient, stacks);
            }
        });
    }

    /**
     * Splits one source stack across the distribution's recipients through the
     * insertion funnel and returns the first leftover (empty when everything
     * landed). Party-overflow leftovers that do not fit their recipient spawn
     * as fresh entities at the source position, so nothing is ever destroyed.
     */
    private static ItemStack distributeStack(
            Distribution distribution,
            ServerLevel level,
            PartyAmount amount,
            Map<UUID, List<ItemStack>> notifications,
            Vec3 sourcePosition,
            ItemStack stack) {
        int[] shares = PartyLootRules.distribute(
                stack.getCount(),
                distribution.recipients().size(),
                distribution.primaryIndex(),
                amount);
        List<ItemStack> leftovers = new ArrayList<>();
        for (int i = 0; i < shares.length; i++) {
            if (shares[i] <= 0) {
                continue;
            }
            ItemStack share = stack.copy();
            share.setCount(shares[i]);
            ItemStack leftover = DropInserter.insert(
                    distribution.players().get(i),
                    share,
                    notifications.get(distribution.recipients().get(i)));
            if (!leftover.isEmpty()) {
                leftovers.add(leftover);
            }
        }
        if (leftovers.isEmpty()) {
            return ItemStack.EMPTY;
        }
        for (int i = 1; i < leftovers.size(); i++) {
            level.addFreshEntity(new ItemEntity(
                    level, sourcePosition.x, sourcePosition.y, sourcePosition.z, leftovers.get(i)));
        }
        return leftovers.get(0);
    }

    /**
     * Coin entities spawned at the victim during this kill (issue #11):
     * Lightman's Currency drops mob coins itself on LivingDeathEvent, which
     * fires before this event, so they exist only in the world. Only coins
     * spawned this tick are taken - older ground coins belong to vanilla
     * pickup (and Lightman's Currency's own wallet divert) - and only while
     * Lightman's Currency is loaded and {@code drops.lightmansCoins} is on
     * (issue #13), so their absence or the toggle changes nothing.
     */
    private static List<ItemEntity> collectFreshCoins(ServerLevel level, LivingEntity victim) {
        if (!ModList.get().isLoaded("lightmanscurrency")
                || !QuickLootConfig.SERVER.lightmansCoins.get()) {
            return List.of();
        }
        List<ItemEntity> fresh = new ArrayList<>();
        AABB aroundVictim = new AABB(victim.position(), victim.position()).inflate(2.0);
        for (ItemEntity entity : level.getEntitiesOfClass(ItemEntity.class, aroundVictim)) {
            if (entity.getAge() != 0) {
                continue;
            }
            ItemStack stack = entity.getItem();
            if (!stack.isEmpty() && LightmansCurrencyIntegration.isCoinAllowed(stack)) {
                fresh.add(entity);
            }
        }
        return fresh;
    }

    /**
     * Records a main-hand right-click on a living entity for the harvest
     * spawns of the same tick - Ice and Fire's corpse ladder and any mod that
     * spawns harvest items on the spot (issue #23). Server side only; the
     * items spawn inside the interaction that follows this event.
     */
    @SubscribeEvent
    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (event.getHand() != InteractionHand.MAIN_HAND
                || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        recordHarvestInteraction(player, event.getTarget(), event.getLevel().getGameTime());
    }

    /** Remembers the interaction; the join handler spends it. Gated like the coin scoop. */
    private static void recordHarvestInteraction(ServerPlayer player, Entity target, long time) {
        QuickLootConfig.Server config = QuickLootConfig.SERVER;
        if (!config.enabled.get() || !config.mobDrops.get() || !config.corpseHarvest.get()
                || !(target instanceof LivingEntity)) {
            return;
        }
        PENDING_HARVESTS.values().removeIf(pending -> pending.time() < time);
        PENDING_HARVESTS.put(target, new PendingHarvest(player, time));
    }

    /**
     * Claims what just joined the world: a break's experience orb, a break's
     * extra freshly popped item, or - if no break owns the spawn - an item at
     * a recorded corpse. Dispatch order matters: the {@link #scooping} guard
     * lets our own overflow spawns through to the ground, an
     * {@link ExperienceOrb} can only ever concern a pending break, and an
     * item a pending break declines still reaches the corpse path. Server
     * side only; client joins never resolve here.
     */
    @SubscribeEvent
    public static void onEntityJoin(EntityJoinLevelEvent event) {
        if (scooping || !(event.getLevel() instanceof ServerLevel level)) {
            return;
        }
        if (event.getEntity() instanceof ExperienceOrb orb) {
            scoopBlockExperience(event, orb, level);
            return;
        }
        if (event.getEntity() instanceof ItemEntity item
                && item.getAge() == 0
                && scoopBlockDrop(event, item, level)) {
            return;
        }
        scoopCorpseDrop(event, level);
    }

    /**
     * Claims one freshly joined extra product for the break recorded at its
     * position this tick: a fully absorbed stack never joins the world, and a
     * claimed-but-unchanged stack still joins untouched (the inventory was
     * simply full). Returns whether a pending break owned the claim so the
     * corpse path cannot double-claim it. Lightman's Currency coins are
     * always declined: kill coins near a fresh break must keep resolving
     * through {@link #collectFreshCoins}, and block-dropped coins fall back
     * to vanilla pickup (documented edge, issue #11).
     *
     * <p>The break's main drops never reach this method: {@code BlockDropsEvent}
     * absorbs them from the event list before they spawn, so a pending only
     * ever sees products popped outside that list (issue #31).</p>
     */
    private static boolean scoopBlockDrop(
            EntityJoinLevelEvent event, ItemEntity item, ServerLevel level) {
        ItemStack stack = item.getItem();
        if (stack.isEmpty()) {
            return false;
        }
        if (ModList.get().isLoaded("lightmanscurrency")
                && LightmansCurrencyIntegration.isCoinAllowed(stack)) {
            return false;
        }
        PendingBreak pending = matchingBreak(level, item.position(), event.loadedFromDisk());
        if (pending == null || !pending.insertItems) {
            return false;
        }
        ItemStack leftover = DropInserter.insert(pending.player, stack, pending.notifications);
        if (leftover.isEmpty()) {
            event.setCanceled(true);
        } else if (leftover.getCount() != stack.getCount()) {
            item.setItem(leftover);
        }
        return true;
    }

    /**
     * Claims the break's extra experience orb the moment it would join: the
     * points are awarded to the breaker immediately, only the toast waits for
     * the tick-end flush. Without a pending - or with the XP half gated off -
     * the orb stays in the world and vanilla pickup applies, exactly as if
     * the mod were off. Awarding before canceling keeps the points safe even
     * if the cancellation were ever refused. The break's own experience never
     * reaches this method: {@code BlockDropsEvent} awards it in-event and
     * zeroes the amount, so no orb spawns for it.
     */
    private static void scoopBlockExperience(
            EntityJoinLevelEvent event, ExperienceOrb orb, ServerLevel level) {
        PendingBreak pending = matchingBreak(level, orb.position(), event.loadedFromDisk());
        if (pending == null || !pending.awardXp) {
            return;
        }
        int value = orb.getValue();
        event.setCanceled(true);
        pending.xp += value;
        XpAwards.award(pending.player, value);
    }

    /**
     * The pending break whose recorded position this spawn belongs to, newest
     * first so the most recent break at overlapping spots owns its own
     * products. Same dimension, same game tick, inside the break's one-block
     * bubble - and never a spawn loaded from disk, whose age says nothing
     * about where it was saved. Returns {@code null} when nothing claims the
     * spawn, which is what sends it to the corpse path or vanilla pickup.
     */
    private static PendingBreak matchingBreak(
            ServerLevel level, Vec3 position, boolean loadedFromDisk) {
        if (loadedFromDisk) {
            return null;
        }
        long now = level.getGameTime();
        for (int i = PENDING_BREAKS.size() - 1; i >= 0; i--) {
            PendingBreak pending = PENDING_BREAKS.get(i);
            if (pending.level == level
                    && pending.gameTime == now
                    && new AABB(pending.pos).inflate(1.0).contains(position)) {
                return pending;
            }
        }
        return null;
    }

    /**
     * Scoops an item spawned at a recorded corpse during the same tick into
     * the harvester's distribution, mirroring {@link #collectFreshCoins}:
     * fully absorbed items never join the world, a partial absorption joins
     * with the leftover count, and the distribution's own overflow spawns
     * pass through behind the {@link #scooping} guard to land on the ground.
     * Never widened past same-tick spawns at the corpse, or it starts taking
     * ground drops that belong to vanilla pickup.
     */
    private static void scoopCorpseDrop(EntityJoinLevelEvent event, ServerLevel level) {
        QuickLootConfig.Server config = QuickLootConfig.SERVER;
        if (!config.enabled.get() || !config.mobDrops.get() || !config.corpseHarvest.get()
                || PENDING_HARVESTS.isEmpty()
                || !(event.getEntity() instanceof ItemEntity item)
                || item.getAge() != 0) {
            return;
        }
        long now = level.getGameTime();
        for (Map.Entry<Entity, PendingHarvest> entry : PENDING_HARVESTS.entrySet()) {
            PendingHarvest pending = entry.getValue();
            AABB atCorpse = new AABB(entry.getKey().position(), entry.getKey().position()).inflate(2.0);
            if (pending.time() != now || !atCorpse.contains(item.position())) {
                continue;
            }
            Distribution distribution = distributionFor(
                    (LivingEntity) entry.getKey(), pending.player(), level, PartyBridgeRegistry.current());
            Map<UUID, List<ItemStack>> notifications = new LinkedHashMap<>();
            for (UUID id : distribution.recipients()) {
                notifications.put(id, new ArrayList<>());
            }
            ItemStack leftover;
            scooping = true;
            try {
                leftover = distributeStack(
                        distribution, level, distribution.amount(), notifications,
                        item.position(), item.getItem());
            } finally {
                scooping = false;
            }
            if (leftover.isEmpty()) {
                event.setCanceled(true);
            } else if (leftover.getCount() != item.getItem().getCount()) {
                item.setItem(leftover);
            }
            notifications.forEach((id, stacks) -> {
                ServerPlayer recipient = level.getServer().getPlayerList().getPlayer(id);
                if (recipient != null) {
                    InsertNotifier.send(recipient, stacks);
                }
            });
            return;
        }
    }

    @SubscribeEvent
    public static void onLivingXpDrop(LivingExperienceDropEvent event) {
        handleLivingXpDrop(event, PartyBridgeRegistry.current());
    }

    /**
     * Kill experience with the kill's party recipients and amount matrix,
     * gated by {@code enabled} + {@code mobExperience} (independent of
     * {@code mobDrops}, issue #13), awarded directly instead of spawning an
     * orb (the event amount is mutated to 0, never canceled). The bridge
     * overload mirrors {@link #handleLivingDrops} as the GameTest seam.
     */
    public static void handleLivingXpDrop(LivingExperienceDropEvent event, PartyBridge bridge) {
        QuickLootConfig.Server config = QuickLootConfig.SERVER;
        if (!config.enabled.get() || !config.mobExperience.get()) {
            return;
        }
        int xp = event.getDroppedExperience();
        if (xp <= 0) {
            return;
        }
        if (!(event.getAttackingPlayer() instanceof ServerPlayer killer)) {
            return;
        }
        if (!(event.getEntity().level() instanceof ServerLevel level)) {
            return;
        }
        Distribution distribution = distributionFor(event.getEntity(), killer, level, bridge);

        // Zero first: if anything below were to fail, XP is lost at worst and
        // never duplicated by an orb spawn.
        event.setDroppedExperience(0);
        int[] shares = PartyLootRules.distribute(
                xp,
                distribution.recipients().size(),
                distribution.primaryIndex(),
                distribution.amount());
        for (int i = 0; i < shares.length; i++) {
            if (shares[i] <= 0) {
                continue;
            }
            ServerPlayer recipient = distribution.players().get(i);
            XpAwards.award(recipient, shares[i]);
            InsertNotifier.send(recipient, List.of(), shares[i]);
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        handleBlockBreak(event);
    }

    /**
     * Records what a break's own listener-popped products may take so
     * {@link #onEntityJoin} can claim them. NeoForge hands the main drops
     * over separately in {@code BlockDropsEvent} - that path needs no pending
     * - but products other mods pop from their own break listeners never
     * enter that list: Apotheosis' Boon of the Earth rolls its ore from a
     * LOW-priority listener through {@code Block.popResource} (issue #31),
     * whose item joins before a LOWEST-priority record would exist. Running
     * at {@link EventPriority#HIGHEST} puts the pending ahead of every
     * listener so the shape is claimed; nothing is inserted here, the pending
     * just remembers the breaker, the spot and the two independently gated
     * halves (issue #13): items ride {@code blockDrops}, XP rides
     * {@code blockExperience}, and with both off (or master off) the break is
     * left entirely alone.
     *
     * <p>The XP half mirrors the gates {@code popExperience} applies when it
     * runs: with {@code doTileDrops} off vanilla spawns no orb, and during a
     * block-snapshot restore vanilla's own drops are being replayed - neither
     * may be re-awarded here. The break's own experience needs no such
     * pending: {@code BlockDropsEvent} awards it in-event and zeroes the
     * amount, so no orb spawns for it.</p>
     *
     * <p>The event is never mutated or canceled - canceling it would prevent
     * the break itself. The default {@code receiveCanceled = false} still
     * skips pre-canceled breaks (adventure mode, spectators, protection mods
     * cancelling before delivery); a break canceled <em>after</em> this
     * handler leaves a pending that expires unused at tick end, which is
     * harmless - a canceled break spawns nothing at that position, and the
     * empty flush sends nothing.</p>
     *
     * <p>The breaker is resolved behind a fake when the event carries one:
     * Apotheosis' Chainsaw fells extra logs through a FakePlayer built from
     * the owner's UUID (issue #31), and crediting that fake's throwaway
     * inventory would swallow the drops. A fake belonging to nobody (machine
     * breaks, the default profile) resolves to nothing and leaves the break
     * to vanilla.</p>
     */
    public static void handleBlockBreak(BlockEvent.BreakEvent event) {
        QuickLootConfig.Server config = QuickLootConfig.SERVER;
        if (!config.enabled.get()) {
            return;
        }
        if (!(event.getLevel() instanceof ServerLevel level)) {
            return;
        }
        boolean insertItems = config.blockDrops.get();
        boolean awardXp = config.blockExperience.get()
                && level.getGameRules().getBoolean(GameRules.RULE_DOBLOCKDROPS)
                && !level.restoringBlockSnapshots;
        if (!insertItems && !awardXp) {
            return;
        }
        // Apotheosis' Chainsaw breaks extra logs through a FakePlayer built
        // from the owner's UUID (issue #31); resolve the player behind it or
        // the drops would be swallowed by the fake's throwaway inventory.
        Player breaker = event.getPlayer();
        if (breaker instanceof FakePlayer) {
            breaker = level.getServer().getPlayerList().getPlayer(breaker.getUUID());
        }
        if (!(breaker instanceof ServerPlayer player)) {
            return;
        }
        PENDING_BREAKS.add(new PendingBreak(
                player, level, event.getPos(), level.getGameTime(), insertItems, awardXp));
    }

    @SubscribeEvent
    public static void onBlockDrops(BlockDropsEvent event) {
        handleBlockDrops(event);
    }

    /**
     * Break-loot insertion with a direct experience award to the breaker. No
     * party distribution (items or XP), never canceled - the amount mutation
     * alone turns the vanilla {@code popExperience} into a no-op. The two
     * halves have their own switches (issue #13): items ride
     * {@code blockDrops}, XP rides {@code blockExperience}; with both off (or
     * master off) the event is left entirely alone.
     *
     * <p>The award mirrors the gates {@code popExperience} applies downstream
     * of the event: with {@code doTileDrops} off, or during a block-snapshot
     * restore, vanilla spawns no orb, so nothing may be awarded here either.
     * The item side needs no such check - the captured drop list is already
     * empty under those gates.</p>
     *
     * <p>A fake breaker resolves to the real player behind it first (issue
     * #31): {@code FakePlayer} is a {@link ServerPlayer}, so without the
     * resolution a Chainsaw break's main drops would land in the fake's
     * throwaway inventory and be swallowed. A fake belonging to nobody
     * resolves to nothing and leaves the break to vanilla.</p>
     */
    public static void handleBlockDrops(BlockDropsEvent event) {
        QuickLootConfig.Server config = QuickLootConfig.SERVER;
        if (!config.enabled.get()) {
            return;
        }
        boolean insertItems = config.blockDrops.get();
        boolean awardXp = config.blockExperience.get();
        if (!insertItems && !awardXp) {
            return;
        }
        Entity breaker = event.getBreaker();
        if (breaker instanceof FakePlayer) {
            breaker = event.getLevel().getServer().getPlayerList().getPlayer(breaker.getUUID());
        }
        if (!(breaker instanceof ServerPlayer player)) {
            return;
        }
        List<ItemStack> notifications = new ArrayList<>();
        if (insertItems) {
            List<ItemEntity> drops = new ArrayList<>(event.getDrops());
            List<ItemEntity> absorbed = new ArrayList<>();
            for (ItemEntity entity : drops) {
                ItemStack leftover = DropInserter.insert(player, entity.getItem(), notifications);
                if (leftover.isEmpty()) {
                    absorbed.add(entity);
                } else if (leftover.getCount() != entity.getItem().getCount()) {
                    entity.setItem(leftover);
                }
            }
            event.getDrops().removeAll(absorbed);
        }

        ServerLevel level = event.getLevel();
        int xp = event.getDroppedExperience();
        int awarded = 0;
        if (awardXp
                && xp > 0
                && level.getGameRules().getBoolean(GameRules.RULE_DOBLOCKDROPS)
                && !level.restoringBlockSnapshots) {
            event.setDroppedExperience(0);
            XpAwards.award(player, xp);
            awarded = xp;
        }
        InsertNotifier.send(player, notifications, awarded);
    }

    /**
     * Flushes every pending break once the tick it ran in is over: by then
     * the break's extra products - spawned inside the break's own call stack
     * or its listeners' - have all been claimed, so one Loot Journal
     * notification per pending covers everything, and the list starts empty
     * for the next tick's breaks. {@link ServerTickEvent.Post} rather than
     * {@code Pre}: a player's break arrives in the packet batch <em>after</em>
     * a tick, so the very next event is that batch's following tick-end, and
     * the same-tick guard in {@link #matchingBreak} keeps the pending inert
     * for every spawn that tick produces anyway.
     */
    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        if (PENDING_BREAKS.isEmpty()) {
            return;
        }
        // One notification per player for the tick: a multi-block break
        // records several pendings, and one tick of one player's blocks
        // belongs in one Loot Journal entry anyway.
        Map<ServerPlayer, PendingBreak> merged = new LinkedHashMap<>();
        for (PendingBreak pending : PENDING_BREAKS) {
            PendingBreak bucket = merged.get(pending.player);
            if (bucket == null) {
                merged.put(pending.player, pending);
            } else {
                bucket.notifications.addAll(pending.notifications);
                bucket.xp += pending.xp;
            }
        }
        PENDING_BREAKS.clear();
        merged.forEach((player, bucket) -> InsertNotifier.send(player, bucket.notifications, bucket.xp));
    }

    /**
     * The distribution for the kill currently being processed, resolved at
     * most once per killed entity: the first handler to run resolves it
     * (advancing round robin) and records it; every later handler for the same
     * kill reuses the plan instead of advancing again. A miss (a different
     * kill, or the killer named by the two events differs) resolves fresh and
     * overwrites, so a stale entry can never serve the wrong kill.
     *
     * <p>The experience event names its killer as the last attacking player,
     * the drops event as the damage source's entity; those are the same player
     * for any player kill, and a mismatch deliberately falls back to a fresh
     * resolution rather than reusing a plan computed for someone else.</p>
     */
    private static Distribution distributionFor(
            LivingEntity killed, ServerPlayer killer, ServerLevel level, PartyBridge bridge) {
        UUID killerId = killer.getUUID();
        ResolvedKill existing = RESOLVED_KILLS.get(killed);
        if (existing != null && existing.killer().equals(killerId)) {
            return existing.distribution();
        }
        Distribution fresh = resolveDistribution(killer, level, bridge);
        RESOLVED_KILLS.put(killed, new ResolvedKill(killerId, fresh));
        return fresh;
    }

    private static Distribution resolveDistribution(
            ServerPlayer killer, ServerLevel level, PartyBridge bridge) {
        QuickLootConfig.Server config = QuickLootConfig.SERVER;
        if (bridge != null) {
            Optional<ResolvedParty> party = bridge.resolve(level.getServer(), killer.getUUID());
            if (party.isPresent() && party.get().members().contains(killer.getUUID())) {
                // Overrides need the party id, so the party resolves before the
                // enabled gate (issue #21): config AND override, default true -
                // a party can opt out, never in against a disabled server.
                Map<String, String> overrides =
                        bridge.settingOverrides(level.getServer(), party.get().id());
                boolean enabled = config.partyEnabled.get()
                        && PartySettingOverrides.enabled(overrides, true);
                if (enabled) {
                    List<UUID> eligible = eligibleMembers(level, party.get().members());
                    if (eligible.size() > 1) {
                        PartyRule rule = PartySettingOverrides.lootRule(
                                overrides, config.partyLootRule.get());
                        PartyAmount amount = PartySettingOverrides.lootAmount(
                                overrides, config.partyLootAmount.get());
                        // Round robin is the only rule that consumes rotation state.
                        long counter = rule == PartyRule.ROUND_ROBIN
                                ? PartyRotation.next(level.getServer(), party.get().id())
                                : 0L;
                        List<UUID> recipients = PartyLootRules.recipients(rule, eligible, killer.getUUID(), counter);
                        List<ServerPlayer> players = new ArrayList<>(recipients.size());
                        boolean allReachable = true;
                        for (UUID id : recipients) {
                            ServerPlayer member = level.getServer().getPlayerList().getPlayer(id);
                            if (member == null) {
                                allReachable = false;
                                break;
                            }
                            players.add(member);
                        }
                        if (allReachable && !players.isEmpty()) {
                            return new Distribution(
                                    recipients,
                                    players,
                                    PartyLootRules.primaryIndex(recipients, killer.getUUID()),
                                    amount);
                        }
                    }
                }
            }
        }
        return new Distribution(
                List.of(killer.getUUID()), List.of(killer), 0, config.partyLootAmount.get());
    }

    /** Online members in the killed mob's dimension, in stable party order. */
    private static List<UUID> eligibleMembers(ServerLevel level, List<UUID> members) {
        List<UUID> eligible = new ArrayList<>();
        for (UUID id : members) {
            ServerPlayer member = level.getServer().getPlayerList().getPlayer(id);
            if (member != null && member.level().dimension() == level.dimension()) {
                eligible.add(id);
            }
        }
        return eligible;
    }

    /**
     * One kill's distribution plan: ordered recipients, their resolved players
     * (parallel list), the index of the primary recipient for
     * OWNER_ONLY/remainder rules, and the effective amount matrix (issue #21:
     * party override else server config - resolved once so the item and XP
     * paths cannot disagree). Falls back to a solo plan for non-party kills.
     */
    public record Distribution(
            List<UUID> recipients, List<ServerPlayer> players, int primaryIndex, PartyAmount amount) {
    }
}
