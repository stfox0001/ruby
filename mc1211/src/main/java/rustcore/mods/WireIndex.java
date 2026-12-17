package rustcore.mods;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

/**
 * Immersive Engineering walks every connector of the level for each chunk a player starts or stops to see (getAllConnectorsIn), and every
 * wire network of the level on every tick (GlobalWireNetwork.update), also those with nothing to do. Both grow with the explored world;
 * on a DeceasedCraft world they were 40% of the Server thread, in the window where every region waits.
 * Here the connectors are also kept by chunk, and update visits only networks that have a ticking handler or a task for the next tick.
 * -Druby.mods.wireIndex=false turns it off; -Druby.mods.check=true compares with the full walks.
 */
public final class WireIndex {
    public static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.mods.wireIndex")));
    public static final AtomicLong nets = new AtomicLong(), ticked = new AtomicLong(), missed = new AtomicLong();
    private static final org.slf4j.Logger LOG = LogUtils.getLogger();

    /** On LocalWireNetwork. */
    public interface Net {
        /** Nothing to do in update: no ticking handler, no task for the next tick. */
        boolean rustcore$idle();

        void rustcore$owner(Nets nets);
    }

    private static final MethodHandle POSITION;

    static {
        MethodHandle h = null;
        try {
            h = MethodHandles.lookup().unreflect(Class.forName("blusunrize.immersiveengineering.api.wires.ConnectionPoint", false, WireIndex.class.getClassLoader())
                .getMethod("position")).asType(MethodType.methodType(Object.class, Object.class));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            LOG.warn("[ruby] Immersive Engineering's wire classes look different here; its connectors are searched as it does it ({})", e.toString());
        }
        POSITION = h;
    }

    private static long chunk(Object point) {
        try {
            BlockPos p = (BlockPos) (Object) POSITION.invokeExact(point);
            return ChunkPos.asLong(p.getX() >> 4, p.getZ() >> 4);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     *  localNetsByPos, with its keys also by chunk. Every way to add or remove a key that the mod uses is
     *  followed, under the map's own lock, as regions may change wires at the same time. Lock order: Points, then Nets. */
    public static final class Points extends HashMap<Object, Object> {
        private final transient Map<Long, Set<Object>> chunks = new HashMap<>();

        @Override public synchronized Object get(Object k) {
            return super.get(k);
        }

        @Override public synchronized boolean containsKey(Object k) {
            return super.containsKey(k);
        }

        private void in(Object k) {
            chunks.computeIfAbsent(chunk(k), c -> new java.util.LinkedHashSet<>(4)).add(k);
        }

        @Override public synchronized Object put(Object k, Object v) {
            Object old = super.put(k, v);
            in(k);
            return old;
        }

        @Override public synchronized Object putIfAbsent(Object k, Object v) {
            Object old = super.putIfAbsent(k, v);
            in(k);
            return old;
        }

        @Override public synchronized void putAll(Map<?, ?> m) {
            m.forEach(this::put);
        }

        @Override public synchronized Object computeIfAbsent(Object k, Function<? super Object, ?> f) {
            Object v = super.computeIfAbsent(k, f);
            if (v != null) in(k);
            return v;
        }

        @Override public synchronized Object compute(Object k, java.util.function.BiFunction<? super Object, ? super Object, ?> f) {
            Object v = super.compute(k, f);
            if (v != null) in(k);
            return v;
        }

        @Override public synchronized Object merge(Object k, Object v, java.util.function.BiFunction<? super Object, ? super Object, ?> f) {
            Object r = super.merge(k, v, f);
            if (r != null) in(k);
            return r;
        }

        @Override public synchronized Object remove(Object k) {
            Object old = super.remove(k);
            long c = chunk(k);
            Set<Object> s = chunks.get(c);
            if (s != null && s.remove(k) && s.isEmpty()) chunks.remove(c);
            return old;
        }

        @Override public synchronized void clear() {
            super.clear();
            chunks.clear();
        }

        /** As getAllConnectorsIn. A key taken away through a view is filtered here. */
        public synchronized Collection<Object> in(ChunkPos pos) {
            List<Object> out = new ArrayList<>();
            Set<Object> s = chunks.get(pos.toLong());
            if (s != null) for (Object k : s) if (containsKey(k)) out.add(k);
            if (RailIndex.CHECK) {
                Set<Object> all = new HashSet<>();
                for (Object k : keySet()) if (chunk(k) == pos.toLong()) all.add(k);
                if ((all.size() != out.size() || !all.containsAll(out)) && missed.incrementAndGet() <= 20)
                    LOG.error("[ruby] wire index: chunk {} has {} connectors, the index gave {}", pos, all.size(), out.size());
            }
            return out;
        }
    }

    /** localNetSet, with the networks that may have work. */
    public static final class Nets extends ReferenceOpenHashSet<Object> {
        private final transient ReferenceOpenHashSet<Object> awake = new ReferenceOpenHashSet<>();

        @Override public synchronized boolean add(Object net) {
            boolean added = super.add(net);
            if (net instanceof Net n) n.rustcore$owner(this);
            wake(net);
            return added;
        }

        @Override public synchronized boolean remove(Object net) {
            awake.remove(net);
            return super.remove(net);
        }

        @Override public synchronized void clear() {
            awake.clear();
            super.clear();
        }

        public synchronized void wake(Object net) {
            awake.add(net);
        }

        /** What update has to visit: the idle ones would do nothing. */
        public synchronized Object[] due(Object[] type) {
            List<Object> out = new ArrayList<>();
            for (Iterator<Object> it = awake.iterator(); it.hasNext(); ) {
                Object net = it.next();
                if (!contains(net) || net instanceof Net n && n.rustcore$idle()) it.remove();
                else out.add(net);
            }
            nets.addAndGet(size());
            ticked.addAndGet(out.size());
            if (RailIndex.CHECK) {
                int busy = 0;
                for (Object net : this) if (!(net instanceof Net n) || !n.rustcore$idle()) busy++;
                if (busy != out.size() && missed.incrementAndGet() <= 20)
                    LOG.error("[ruby] wire index: {} networks have work, the index gave {}", busy, out.size());
            }
            return out.toArray(type);
        }
    }

    public static Map<Object, Object> points(Map<Object, Object> old) {
        if (!ON || POSITION == null || old.getClass() != HashMap.class) return old;
        Points p = new Points();
        p.putAll(old);
        return p;
    }

    public static Set<Object> nets(Set<Object> old) {
        if (!ON || POSITION == null || old.getClass() != ReferenceOpenHashSet.class) return old;
        Nets n = new Nets();
        n.addAll(old);
        return n;
    }

    private WireIndex() {}
}
