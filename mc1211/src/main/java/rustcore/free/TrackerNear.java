package rustcore.free;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSortedSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.Vec3;
import rustcore.RubyProperties;
import rustcore.mixin.free.ChunkMapAccess;
import rustcore.mixin.free.EntityManagerAccess;
import rustcore.mixin.free.EntitySectionsAccess;
import rustcore.mixin.free.FreeServerLevelAccess;
import rustcore.mixin.free.TrackedAccess;

/** Substitutes ordered candidates only for the server thread's ChunkMap.move walk. */
public final class TrackerNear {
    private static final boolean ON =
        !"off".equalsIgnoreCase(System.getProperty(RubyProperties.key("ruby.free.trackerNear"), "on").trim());
    private static final boolean CHECK =
        "on".equalsIgnoreCase(System.getProperty(RubyProperties.key("ruby.free.trackerNearCheck"), "off").trim());
    private static final int MIN_TRACKERS = 128;
    private static final int SAFE_RANGE = 1_000_000; // safe before dedicated broadcast scaling (clamped to at most 1000%)

    private TrackerNear() {}

    /** Same synchronized, open-hash map as before, with the same initial insertion and enumeration order. */
    @SuppressWarnings("unchecked")
    static Int2ObjectMap<Object> install(Int2ObjectMap<?> old) {
        if (old instanceof Table table) return table;
        if (!ON || old.getClass() != Int2ObjectOpenHashMap.class)
            return Int2ObjectMaps.synchronize(new Int2ObjectOpenHashMap<Object>((Int2ObjectMap<Object>) old));
        // Refuse nonsensical mod tracking ranges before scaling can overflow.
        for (var type : BuiltInRegistries.ENTITY_TYPE) {
            int range = type.clientTrackingRange();
            if (range < 0 || range > SAFE_RANGE / 16)
                return Int2ObjectMaps.synchronize(new Int2ObjectOpenHashMap<Object>((Int2ObjectMap<Object>) old));
        }
        return new Table(new Rows(old));
    }

    /** Null asks the caller to leave the original walk in place. No custom tracker callback is invoked here. */
    public static ObjectCollection<?> select(Int2ObjectMap<?> map, ObjectCollection<?> values, ChunkMapAccess chunkMap, ServerPlayer player) {
        if (!ON || !(map instanceof Table table) || Lockstep.on()) return null;
        // A different values iterable from the mixin chain can define its own order or filtering.
        if (values != table.values()) return null;
        Global g = Global.current();
        if (g == null || Thread.currentThread() != g.thread || !g.windowOpen || !g.gate.holdsAll()) return null;
        // Remote-camera/spectator mods sometimes change the meaning of updatePlayer's distance test.
        if (player.isSpectator() || player.getCamera() != player) return null;
        ServerLevel level = player.level();
        if (FreeLevel.of(level) == null || level.getChunkSource().chunkMap != (Object) chunkMap
                || chunkMap.rustcore$entityMap() != map) return null;
        // The 1.21.x updatePlayer first caps getEffectiveRange() by the player's clamped
        // view distance, then tests dx/dz before broadcast and isChunkTracked. Keep ALL Y
        // sections (also conservative if another bounded predicate narrows vertical range).
        // One extra section covers the whole previous/current section and rounding.
        int view = chunkMap.rustcore$trackerViewDistance(player);
        Vec3 at = player.position();
        if (view < 1 || view > 64 || !Double.isFinite(at.x) || !Double.isFinite(at.z)
                || Math.abs(at.x) > 30_000_000 || Math.abs(at.z) > 30_000_000) return null;
        EntitySectionsAccess access = (EntitySectionsAccess)
            ((EntityManagerAccess) ((FreeServerLevelAccess) level).rustcore$entityManager()).rustcore$sections();
        LongSortedSet ids = access.rustcore$sectionIds();
        if (!(ids instanceof SafeLongSortedSet)) return null;
        Long2ObjectMap<?> sections = access.rustcore$sections();
        long start = RegionReport.ON ? System.nanoTime() : 0;
        int total;
        ObjectCollection<?> out;
        synchronized (table) {
            total = table.rows.size();
            out = table.select(ids, sections, player, view, at);
        }
        if (RegionReport.ON) table.report(level, total, out, start);
        return out;
    }

    /** Fastutil slot indices match iteration rank: null key at n, then nonempty slots n-1..0. */
    private static final class Rows extends Int2ObjectOpenHashMap<Object> {
        private Table table;

        @SuppressWarnings("unchecked")
        Rows(Int2ObjectMap<?> old) {
            super((Int2ObjectMap<Object>) old);
        }

        int slot(int id) {
            if (id == 0) return containsNullKey ? n : -1;
            for (int s = HashCommon.mix(id) & mask; key[s] != 0; s = (s + 1) & mask) {
                if (key[s] == id) return s;
            }
            return -1;
        }

        Object at(int slot) {
            return value[slot];
        }

        @Override
        public Object put(int id, Object tracker) {
            Object old = super.put(id, tracker);
            if (table != null && old != tracker) table.replaceRow(id, old, tracker);
            return old;
        }

        @Override
        public Object remove(int id) {
            Object old = super.remove(id);
            if (table != null && old != null) table.replaceRow(id, old, null);
            return old;
        }

        @Override
        public void clear() {
            if (table != null) for (Object row : values()) table.detached(row);
            super.clear();
        }
    }

    /** Monitor remains the map itself so other synchronized tracker walks keep the same lock. */
    private static final class Table extends Int2ObjectMaps.SynchronizedMap<Object> {
        private final Rows rows;
        private final IdentityHashMap<Object, Seen> registered = new IdentityHashMap<>();
        private final IdentityHashMap<ServerPlayerConnection, Set<Seen>> watchers = new IdentityHashMap<>();
        private boolean unsafe;
        private ObjectCollection<Object> orderedValues;
        private long reportAt, samples, indexed, full, calls, selected, queryNanos;

        Table(Rows rows) {
            super(rows);
            this.rows = rows;
            rows.table = this;
            for (var entry : rows.int2ObjectEntrySet()) attached(entry.getIntKey(), entry.getValue());
        }

        @Override
        public synchronized ObjectCollection<Object> values() {
            // Fastutil versions differ on memoizing their synchronized views. Pin a live stock view
            // so the mixin-chain identity test does not discard the usual original call.
            if (orderedValues == null) orderedValues = super.values();
            return orderedValues;
        }

        private void replaceRow(int id, Object old, Object tracker) {
            if (old != null) detached(old);
            if (tracker != null) attached(id, tracker);
        }

        private void attached(int id, Object row) {
            if (unsafe) return;
            if (!(row instanceof TrackedAccess tracked) || tracked.rustcore$entity().getId() != id
                    || tracked.rustcore$trackerBaseRange() < 0 || tracked.rustcore$trackerBaseRange() > SAFE_RANGE
                    || registered.containsKey(row)) {
                disable();
                return;
            }
            Set<ServerPlayerConnection> original = tracked.rustcore$seenBy();
            if (original == null || original instanceof Seen) {
                disable();
                return;
            }
            Seen seen = new Seen(this, row, original);
            registered.put(row, seen);
            tracked.rustcore$setSeenBy(seen);
            for (ServerPlayerConnection connection : original) link(seen, connection, true);
        }

        private void detached(Object row) {
            Seen seen = registered.remove(row);
            if (seen == null) return;
            seen.live = false;
            for (ServerPlayerConnection connection : seen.original) link(seen, connection, false);
            TrackedAccess tracked = (TrackedAccess) row;
            if (tracked.rustcore$seenBy() == seen) tracked.rustcore$setSeenBy(seen.original);
            else unsafe = true;
        }

        private void disable() {
            unsafe = true;
            for (Object row : new ObjectArrayList<>(registered.keySet())) detached(row);
        }

        private void link(Seen seen, ServerPlayerConnection connection, boolean add) {
            if (add) {
                watchers.computeIfAbsent(connection, ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).add(seen);
            } else {
                Set<Seen> linked = watchers.get(connection);
                if (linked != null && linked.remove(seen) && linked.isEmpty()) watchers.remove(connection);
            }
        }

        private ObjectCollection<?> select(LongSortedSet ids, Long2ObjectMap<?> sections, ServerPlayer player, int view, Vec3 at) {
            int total = rows.size();
            if (unsafe || player.connection == null) return null;
            if (registered.size() != total) {
                disable();
                return null;
            }
            if (total < MIN_TRACKERS) return null;
            int own = rows.slot(player.getId());
            if (own < 0 || !(rows.at(own) instanceof TrackedAccess self) || self.rustcore$entity() != player) return null;
            // Always include self and currently paired trackers to preserve vanilla un-tracking on teleport.
            IntOpenHashSet candidates = new IntOpenHashSet();
            candidates.add(own);
            Set<Seen> linked = watchers.get(player.connection);
            if (linked != null) for (Seen seen : linked) {
                int slot = rows.slot(((TrackedAccess) seen.row).rustcore$entity().getId());
                if (slot < 0 || rows.at(slot) != seen.row) {
                    disable();
                    return null;
                }
                candidates.add(slot);
            }
            int maximum = total - total / 4;
            if (candidates.size() >= maximum) return null;
            int x = Mth.floor(at.x) >> 4, z = Mth.floor(at.z) >> 4, radius = view + 1;
            if (!box(ids, sections, x, z, radius, candidates, maximum, x, z, false)) return null;
            SectionPos old = player.getLastSectionPos();
            if (old != null && (old.x() != x || old.z() != z)) {
                if (Math.abs((long) old.x()) > 1_900_000 || Math.abs((long) old.z()) > 1_900_000) return null;
                if (!box(ids, sections, old.x(), old.z(), radius, candidates, maximum, x, z, true)) return null;
            }
            if (CHECK && !check(player, view, at, candidates)) return null;
            int[] slots = candidates.toIntArray();
            Arrays.sort(slots);
            ObjectArrayList<Object> ordered = new ObjectArrayList<>(slots.length);
            for (int i = slots.length - 1; i >= 0; --i) ordered.add(rows.at(slots[i]));
            if (CHECK) {
                int cursor = 0;
                for (Object row : rows.values()) {
                    int slot = rows.slot(((TrackedAccess) row).rustcore$entity().getId());
                    if (candidates.contains(slot) && (cursor >= ordered.size() || row != ordered.get(cursor++))) {
                        disable();
                        Global.LOG.warn("[free] trackerNear audit found a changed iteration order. The full walk will be used.");
                        return null;
                    }
                }
            }
            return ordered;
        }

        // Signed SectionPos sorts by X then unsigned packed Z/Y; split at Z=0 to cover full Y columns.
        private boolean box(LongSortedSet ids, Long2ObjectMap<?> sections, int x, int z, int radius,
                IntOpenHashSet out, int maximum, int currentX, int currentZ, boolean avoidCurrent) {
            for (int cx = x - radius; cx <= x + radius; cx++) {
                int lo = z - radius, hi = z + radius;
                if (avoidCurrent && cx >= currentX - radius && cx <= currentX + radius) {
                    if (!span(ids, sections, cx, lo, Math.min(hi, currentZ - radius - 1), out, maximum)) return false;
                    lo = Math.max(lo, currentZ + radius + 1);
                }
                if (!span(ids, sections, cx, lo, hi, out, maximum)) return false;
            }
            return true;
        }

        private boolean span(LongSortedSet ids, Long2ObjectMap<?> sections, int x, int lo, int hi,
                IntOpenHashSet out, int maximum) {
            if (lo > hi) return true;
            if (lo < 0 && hi >= 0) {
                return span(ids, sections, x, lo, -1, out, maximum)
                    && span(ids, sections, x, 0, hi, out, maximum);
            }
            LongIterator it = ids.subSet(SectionPos.asLong(x, 0, lo), SectionPos.asLong(x, -1, hi) + 1).iterator();
            while (it.hasNext()) {
                if (!(sections.get(it.nextLong()) instanceof EntitySection<?> section) || section.isEmpty()) continue;
                Iterator<?> list = section.getEntities().iterator();
                while (list.hasNext()) {
                    if (!(list.next() instanceof Entity entity)) continue;
                    int slot = rows.slot(entity.getId());
                    if (slot >= 0 && rows.at(slot) instanceof TrackedAccess tracked && tracked.rustcore$entity() == entity)
                        out.add(slot);
                    if (out.size() >= maximum) return false;
                }
            }
            return true;
        }

        private boolean check(ServerPlayer player, int view, Vec3 at, IntOpenHashSet candidates) {
            for (var entry : rows.int2ObjectEntrySet()) {
                if (candidates.contains(rows.slot(entry.getIntKey()))) continue;
                TrackedAccess t = (TrackedAccess) entry.getValue();
                Vec3 pos = t.rustcore$entity().position();
                double dx = at.x - pos.x, dz = at.z - pos.z;
                double limit = Math.min(t.rustcore$effectiveRange(), view * 16);
                if (t.rustcore$seenBy().contains(player.connection) || dx * dx + dz * dz <= limit * limit) {
                    disable();
                    Global.LOG.warn("[free] trackerNear audit found a missed candidate. The full ChunkMap.move walk will be used in this level.");
                    return false;
                }
            }
            return true;
        }

        private void report(ServerLevel level, int total, ObjectCollection<?> out, long start) {
            long now = System.nanoTime();
            if (reportAt == 0) reportAt = now;
            samples++;
            calls += total;
            if (out == null) {
                full++;
                selected += total;
            } else {
                indexed++;
                selected += out.size();
            }
            queryNanos += now - start;
            if (now - reportAt >= 30_000_000_000L) {
                Global.LOG.info("[report] trackerNear {} moves={} indexed={} full={} candidates={}/{} selectMs={}",
                    level.dimension().identifier(), samples, indexed, full, selected, calls, queryNanos / 1_000_000.0);
                reportAt = now;
                samples = indexed = full = calls = selected = queryNanos = 0;
            }
        }
    }

    private static final class Seen extends AbstractSet<ServerPlayerConnection> {
        private final Table table;
        private final Object row;
        private final Set<ServerPlayerConnection> original;
        private boolean live = true;

        Seen(Table table, Object row, Set<ServerPlayerConnection> original) {
            this.table = table;
            this.row = row;
            this.original = original;
        }

        private void changed(ServerPlayerConnection connection, boolean add) {
            synchronized (table) {
                if (live) table.link(this, connection, add);
            }
        }

        @Override public int size() { return original.size(); }
        @Override public boolean contains(Object connection) { return original.contains(connection); }
        @Override public int hashCode() { return original.hashCode(); }
        @Override public boolean equals(Object other) { return original.equals(other instanceof Seen seen ? seen.original : other); }

        @Override
        public boolean add(ServerPlayerConnection connection) {
            if (!original.add(connection)) return false;
            changed(connection, true);
            return true;
        }

        @Override
        public boolean remove(Object connection) {
            if (!original.remove(connection)) return false;
            changed((ServerPlayerConnection) connection, false);
            return true;
        }

        @Override
        public Iterator<ServerPlayerConnection> iterator() {
            Iterator<ServerPlayerConnection> it = original.iterator();
            return new Iterator<>() {
                private ServerPlayerConnection last;

                @Override public boolean hasNext() { return it.hasNext(); }
                @Override public ServerPlayerConnection next() { return last = it.next(); }
                @Override public void remove() {
                    it.remove();
                    changed(last, false);
                }
            };
        }
    }
}
