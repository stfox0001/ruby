package rustcore.mods;

import com.mojang.logging.LogUtils;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Per-graph 16x16 column spatial index narrowing Create's TrackGraph.connectNodes crossing checks.
 * Must be accessed under Create's railway lane or STOP; stale entries are filtered via the graph's map. */
public final class RailIndex {
    public static final boolean ON = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.mods.railIndex")));
    public static final boolean CHECK = "true".equals(System.getProperty(rustcore.RubyProperties.key("ruby.mods.check")));
    public static final AtomicLong queries = new AtomicLong(), given = new AtomicLong(), walked = new AtomicLong(), missed = new AtomicLong();
    private static final int WIDE = 64;
    private static final org.slf4j.Logger LOG = LogUtils.getLogger();

    /** Reflective Create accessors; OK is false if Create's internals differ, leaving the index off. */
    private static final class Access {
        static final MethodHandle NODE_LOCATION, LOCATION_VEC, EDGE_TURN, TURN_BOUNDS;
        static final boolean OK;

        static {
            MethodHandle a = null, b = null, c = null, d = null;
            boolean ok = false;
            try {
                ClassLoader cl = RailIndex.class.getClassLoader();
                String g = "com.simibubi.create.content.trains.graph.";
                MethodHandles.Lookup look = MethodHandles.lookup();
                MethodType plain = MethodType.methodType(Object.class, Object.class);
                a = look.unreflect(Class.forName(g + "TrackNode", false, cl).getMethod("getLocation")).asType(plain);
                b = look.unreflect(Class.forName(g + "TrackNodeLocation", false, cl).getMethod("getLocation")).asType(plain);
                java.lang.reflect.Field turn = Class.forName(g + "TrackEdge", false, cl).getDeclaredField("turn");
                turn.setAccessible(true);
                c = look.unreflectGetter(turn).asType(plain);
                d = look.unreflect(Class.forName("com.simibubi.create.content.trains.track.BezierConnection", false, cl).getMethod("getBounds")).asType(plain);
                ok = true;
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                LOG.warn("[ruby] Create's railway classes look different here; track crossings are searched as Create does it ({})", e.toString());
            }
            NODE_LOCATION = a;
            LOCATION_VEC = b;
            EDGE_TURN = c;
            TURN_BOUNDS = d;
            OK = ok;
        }
    }

    public interface Sync {
        void rustcore$sendAll();
    }

    private static Object call(MethodHandle h, Object o) {
        try {
            return (Object) h.invokeExact(o);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** Drop-in TrackGraph nodes map maintaining the spatial index over its edges. */
    public static final class Nodes extends HashMap<Object, Object> {
        private final transient Map<Object, Map<Object, Object>> edges;
        private transient HashMap<Long, List<Object>> columns;
        private transient List<Object> wide;
        private transient int entries, builtNodes, builtEntries;
        private transient double minX, minZ, maxX, maxZ;

        public Nodes(Map<?, ?> old, Map<Object, Map<Object, Object>> edges) {
            super(old);
            this.edges = edges;
        }

        private void build() {
            columns = new HashMap<>();
            wide = new ArrayList<>();
            entries = 0;
            builtNodes = size();
            minX = minZ = Double.POSITIVE_INFINITY;
            maxX = maxZ = Double.NEGATIVE_INFINITY;
            edges.forEach(this::added);
            builtEntries = entries;
        }

        public void added(Object node, Map<Object, Object> to) {
            if (columns != null && to != null) to.forEach((other, edge) -> added(node, other, edge));
        }

        public void added(Object node, Object other, Object edge) {
            if (columns == null) return;
            AABB b = box(call(Access.NODE_LOCATION, node), call(Access.NODE_LOCATION, other), call(Access.EDGE_TURN, edge));
            minX = Math.min(minX, b.minX);
            minZ = Math.min(minZ, b.minZ);
            maxX = Math.max(maxX, b.maxX);
            maxZ = Math.max(maxZ, b.maxZ);
            int x0 = column(b.minX), x1 = column(b.maxX), z0 = column(b.minZ), z1 = column(b.maxZ);
            if ((x1 - x0 + 1L) * (z1 - z0 + 1L) > WIDE) {
                wide.add(node);
                entries++;
                return;
            }
            for (int x = x0; x <= x1; x++)
                for (int z = z0; z <= z1; z++) {
                    List<Object> l = columns.computeIfAbsent(key(x, z), k -> new ArrayList<>(4));
                    if (l.isEmpty() || l.get(l.size() - 1) != node) {
                        l.add(node);
                        entries++;
                    }
                }
        }

        /** Returns nodes in this graph with an edge whose bounds may intersect q, each once. */
        public Collection<Object> near(AABB q) {
            if (columns == null || entries > 4096 + 2 * builtEntries || size() < builtNodes / 4) build();
            queries.incrementAndGet();
            walked.addAndGet(size());
            if (q.maxX < minX || q.minX > maxX || q.maxZ < minZ || q.minZ > maxZ) return check(q, List.of());
            int x0 = column(q.minX), x1 = column(q.maxX), z0 = column(q.minZ), z1 = column(q.maxZ);
            if ((x1 - x0 + 1L) * (z1 - z0 + 1L) > columns.size() + 64L) return values();
            Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            List<Object> out = new ArrayList<>();
            take(wide, seen, out);
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) take(columns.get(key(x, z)), seen, out);
            given.addAndGet(out.size());
            return check(q, out);
        }

        private void take(List<Object> from, Set<Object> seen, List<Object> out) {
            if (from == null) return;
            for (Object node : from) if (seen.add(node) && get(call(Access.NODE_LOCATION, node)) == node) out.add(node);
        }

        private Collection<Object> check(AABB q, Collection<Object> out) {
            if (!CHECK) return out;
            Set<Object> have = Collections.newSetFromMap(new IdentityHashMap<>());
            have.addAll(out);
            for (Object node : values()) {
                Map<Object, Object> to = edges.get(node);
                if (to == null || have.contains(node)) continue;
                to.forEach((other, edge) -> {
                    if (box(call(Access.NODE_LOCATION, node), call(Access.NODE_LOCATION, other), call(Access.EDGE_TURN, edge)).intersects(q)
                            && missed.incrementAndGet() <= 20)
                        LOG.error("[ruby] rail index missed an edge near {}", q, new Throwable("where"));
                });
            }
            return out;
        }
    }

    private static int column(double v) {
        return net.minecraft.util.Mth.floor(v) >> 4;
    }

    private static long key(int x, int z) {
        return (long) x << 32 | z & 0xffffffffL;
    }

    private static AABB box(Object from, Object to, Object turn) {
        if (turn != null) return ((AABB) call(Access.TURN_BOUNDS, turn)).inflate(0.5);
        return new AABB((Vec3) call(Access.LOCATION_VEC, from), (Vec3) call(Access.LOCATION_VEC, to)).inflate(0.5);
    }

    /** Returns the inflated query box for a new edge, or null to fall back to Create's full scan. */
    public static AABB query(Object from, Object to, Object turn) {
        return ON && Access.OK ? box(from, to, turn) : null;
    }

    public static Collection<?> nodes(Map<?, ?> nodes, AABB query) {
        return query != null && nodes instanceof Nodes n ? n.near(query) : nodes.values();
    }

    private RailIndex() {}
}
