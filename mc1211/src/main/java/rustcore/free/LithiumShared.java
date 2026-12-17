package rustcore.free;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;

/**
 * Lithium 0.15 (net.caffeinemc) and Radium 0.13 (me.jellysquid) for 1.21.1 keep the state of a level that older versions had in fields of
 * ServerLevel and EntitySectionStorage in one record per level, LithiumData.Data (mixin.util.data_storage): the active navigations, the
 * interners of the block change trackers and the entity movement trackers, the block change callbacks of the chunk sections and the game
 * event dispatchers. All are plain fastutil collections. Mobs, hoppers and chunk steps on every region thread change them at once, which
 * breaks their tables (seen in a large pack: a NullPointerException in the iterator of activeNavigations on the Server thread stopped the server).
 *
 * <p>Every collection gets a replacement with the same content whose methods take its lock. Records cannot be changed, so the record is
 * built again around the replacements and put into the level's field; an interner keeps its identity and gets a new table. The mods read
 * the record from the level on every use and keep no reference to a part of it. What an entry itself holds (a tracker, the callback of
 * one section, the dispatchers of one chunk) belongs to the land it is on, as the entity sections and chunks do.
 *
 * <p>A part of a type not known here is named in a warning instead of being skipped silently.
 */
final class LithiumShared {
    private static final Logger LOG = LogUtils.getLogger();
    private static final String DATA = ".lithium.common.world.LithiumData$Data";

    private LithiumShared() {}

    static void levelMade(ServerLevel level) {
        poiCenters(level);
        for (Field f : Level.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || !f.getType().getName().endsWith(DATA)) continue;
            try {
                f.setAccessible(true);
                Object now = f.get(level);
                if (now == null) {
                    LOG.warn("ruby: the Lithium-family data of {} is missing, left as is", level.dimension().identifier());
                    return;
                }
                Object safe = safe(now, level);
                if (safe == now) return;
                f.set(level, safe);
                if (f.get(level) != safe) throw new IllegalStateException("the field kept its old value");
                LOG.info("ruby: Lithium-family shared data of {} made safe for region threads", level.dimension().identifier());
            } catch (ReflectiveOperationException | RuntimeException e) {
                LOG.error("ruby: cannot make the Lithium-family shared data of {} safe for region threads", level.dimension().identifier(), e);
            }
            return;
        }
    }

    /** The value itself when nothing in it needs a lock, else its replacement with the same content. */
    private static Object safe(Object o, ServerLevel level) throws ReflectiveOperationException {
        if (o == null) return null;
        Class<?> c = o.getClass();
        if (c == ReferenceOpenHashSet.class) return new SyncRefSet<>((ReferenceOpenHashSet<?>) o);
        if (c == Long2ReferenceOpenHashMap.class) return new LongMap<>((Long2ReferenceOpenHashMap<?>) o);
        if (c == LongOpenHashSet.class) return new Longs((LongOpenHashSet) o);
        if (c == SyncRefSet.class || c == LongMap.class || c == Longs.class) return o;
        if (c.getName().endsWith(".LithiumInterner")) {
            interner(o, level);
            return o;
        }
        if (c.isRecord() && c.getName().contains(".lithium.")) {
            RecordComponent[] parts = c.getRecordComponents();
            Class<?>[] types = new Class<?>[parts.length];
            Object[] values = new Object[parts.length];
            boolean changed = false;
            for (int i = 0; i < parts.length; i++) {
                types[i] = parts[i].getType();
                Field f = c.getDeclaredField(parts[i].getName());
                f.setAccessible(true);
                Object before = f.get(o);
                values[i] = safe(before, level);
                changed |= values[i] != before;
            }
            if (!changed) return o;
            Constructor<?> make = c.getDeclaredConstructor(types);
            make.setAccessible(true);
            return make.newInstance(values);
        }
        if (o instanceof java.util.Collection || o instanceof java.util.Map || c.getName().contains(".lithium."))
            LOG.warn("ruby: Lithium-family shared data of {} has a part of type {}, left as is", level.dimension().identifier(), c.getName());
        return o;
    }

    private static void interner(Object interner, ServerLevel level) throws ReflectiveOperationException {
        for (Field f : interner.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            Object now = f.get(interner);
            if (now instanceof Interned) continue;
            if (now != null && now.getClass() == ObjectOpenHashSet.class) f.set(interner, new Interned<>((ObjectOpenHashSet<?>) now));
            else LOG.warn("ruby: a Lithium-family interner of {} holds {}, left as is", level.dimension().identifier(), now == null ? null : now.getClass().getName());
        }
    }

    /** mixin.ai.poi.fast_portals: the chunks around which the POI sections were loaded, one set per level. */
    private static void poiCenters(ServerLevel level) {
        Object poi = level.getPoiManager();
        for (Field f : net.minecraft.world.entity.ai.village.poi.PoiManager.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || !f.getName().contains("preloadedCenterChunks")) continue;
            try {
                f.setAccessible(true);
                Object now = f.get(poi);
                if (now != null && now.getClass() == LongOpenHashSet.class) f.set(poi, new Longs((LongOpenHashSet) now));
                else if (!(now instanceof Longs))
                    LOG.warn("ruby: {} of {} is {}, left as is", f.getName(), level.dimension().identifier(), now == null ? null : now.getClass().getName());
            } catch (ReflectiveOperationException | RuntimeException e) {
                LOG.warn("ruby: cannot replace {} of {}", f.getName(), level.dimension().identifier(), e);
            }
        }
    }

    /** The table of a LithiumInterner: addOrGet and remove, and what the set itself needs for them. */
    static final class Interned<K> extends ObjectOpenHashSet<K> {
        Interned(ObjectOpenHashSet<K> from) {
            super(from);
        }

        @Override
        public synchronized K addOrGet(K k) {
            return super.addOrGet(k);
        }

        @Override
        public synchronized boolean add(K k) {
            return super.add(k);
        }

        @Override
        public synchronized boolean remove(Object k) {
            return super.remove(k);
        }

        @Override
        public synchronized K get(Object k) {
            return super.get(k);
        }

        @Override
        public synchronized boolean contains(Object k) {
            return super.contains(k);
        }

        @Override
        public synchronized int size() {
            return super.size();
        }
    }

    static final class LongMap<V> extends Long2ReferenceOpenHashMap<V> {
        LongMap(Long2ReferenceOpenHashMap<V> from) {
            super(from);
            defaultReturnValue(from.defaultReturnValue());
        }

        @Override
        public synchronized V get(long k) {
            return super.get(k);
        }

        @Override
        public synchronized V put(long k, V v) {
            return super.put(k, v);
        }

        @Override
        public synchronized V putIfAbsent(long k, V v) {
            return super.putIfAbsent(k, v);
        }

        @Override
        public synchronized V remove(long k) {
            return super.remove(k);
        }

        @Override
        public synchronized boolean containsKey(long k) {
            return super.containsKey(k);
        }

        @Override
        public synchronized int size() {
            return super.size();
        }
    }

    static final class Longs extends LongOpenHashSet {
        Longs(LongCollection from) {
            super(from);
        }

        @Override
        public synchronized boolean add(long k) {
            return super.add(k);
        }

        @Override
        public synchronized boolean remove(long k) {
            return super.remove(k);
        }

        @Override
        public synchronized boolean contains(long k) {
            return super.contains(k);
        }

        @Override
        public synchronized void clear() {
            super.clear();
        }

        @Override
        public synchronized int size() {
            return super.size();
        }
    }
}
