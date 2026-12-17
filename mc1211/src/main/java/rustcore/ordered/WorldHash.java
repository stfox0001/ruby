package rustcore.ordered;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.Node;
import rustcore.RustCore;

/**
 * Per-tick world hash for the lockstep compare (plan 9.4), written only with -Druby.ordered.hash=&lt;file&gt; (works with ordered
 * off too, so that off and on can be compared). After the entity loop of each level (regions off: Phase.run) one line:
 * {@code <gameTime> <dimension> n=<entities> h=<hash>}; with free regions the lone region of a level writes it after its entity phase
 * (rustcore.free.RegionTick). The hash covers, per entity in the level's own order: id, type, the raw
 * bits of x/y/z and of the motion, yRot/xRot/yHeadRot/yBodyRot, health, onGround, the target's id, the path (count, next index,
 * every node), the state of the entity's random source, and the block states at and below its feet; then the level's random.
 * With -Druby.ordered.hash.detail=true each entity also gets its own line, so tools/ordered/compare.js can name the first
 * entity and field that differ.
 *
 * <p>Only reads: no random draw, no chunk load (the chunk must already be loaded), no change of any game object.
 */
public final class WorldHash {
    public static final String FILE = System.getProperty(rustcore.RubyProperties.key("ruby.ordered.hash"), "").trim();
    public static final boolean ON = !FILE.isEmpty();
    private static final boolean DETAIL = Boolean.getBoolean(rustcore.RubyProperties.key("ruby.ordered.hash.detail"));
    private static BufferedWriter out;
    private static boolean failed;
    private static int lines;
    private static final Map<Class<?>, List<Field>> STATE = new ConcurrentHashMap<>();
    private static Field entityRandom;
    private static boolean randomUnreadable;

    private WorldHash() {}

    /** After the entity loop of one level, on the thread that ran it. */
    public static synchronized void tick(ServerLevel level) {
        if (failed) return;
        try {
            if (out == null) open();
            long h = 0x9E3779B97F4A7C15L;
            int n = 0;
            List<String> detail = DETAIL ? new ArrayList<>() : null;
            for (Entity e : level.getAllEntities()) {
                long eh = entity(level, e, detail);
                h = mix(h ^ eh);
                n++;
            }
            h = mix(h ^ random(level.random instanceof HashedRandom r ? r.hashed() : level.random));
            out.write(level.getGameTime() + " " + level.dimension().identifier() + " n=" + n + " h=" + Long.toHexString(h));
            out.newLine();
            if (detail != null) {
                for (String s : detail) {
                    out.write(s);
                    out.newLine();
                }
            }
            if (++lines % 100 == 0) out.flush();
        } catch (Throwable t) {
            failed = true;
            RustCore.LOG.error("[ruby] ordered hash: writing {} failed, no more hash lines", FILE, t);
        }
    }

    private static void open() throws IOException {
        Path p = Path.of(FILE);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        out = Files.newBufferedWriter(p, StandardCharsets.UTF_8);
        out.write("# ruby ordered hash, ordered=" + OrderedFlag.VALUE + ", detail=" + DETAIL);
        out.newLine();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (WorldHash.class) {
                try {
                    if (out != null) out.flush();
                } catch (IOException ignored) {
                    // Nothing to do at shutdown.
                }
            }
        }, "ruby ordered hash flush"));
        RustCore.LOG.info("[ruby] ordered hash: writing {} (ordered={})", FILE, OrderedFlag.VALUE);
    }

    private static long entity(ServerLevel level, Entity e, List<String> detail) {
        long[] v = new long[24];
        int i = 0;
        v[i++] = e.getId();
        // Stable between runs (identity hash codes are not).
        v[i++] = net.minecraft.world.entity.EntityType.getKey(e.getType()).toString().hashCode();
        v[i++] = Double.doubleToRawLongBits(e.getX());
        v[i++] = Double.doubleToRawLongBits(e.getY());
        v[i++] = Double.doubleToRawLongBits(e.getZ());
        var d = e.getDeltaMovement();
        v[i++] = Double.doubleToRawLongBits(d.x);
        v[i++] = Double.doubleToRawLongBits(d.y);
        v[i++] = Double.doubleToRawLongBits(d.z);
        v[i++] = Float.floatToRawIntBits(e.getYRot());
        v[i++] = Float.floatToRawIntBits(e.getXRot());
        v[i++] = Float.floatToRawIntBits(e.getYHeadRot());
        if (e instanceof LivingEntity l) {
            v[i++] = Float.floatToRawIntBits(l.yBodyRot);
            v[i++] = Float.floatToRawIntBits(l.getHealth());
        } else {
            i += 2;
        }
        v[i++] = e.onGround() ? 1 : 0;
        if (e instanceof Mob m) {
            LivingEntity target = m.getTarget();
            v[i++] = target == null ? -1 : target.getId();
            net.minecraft.world.level.pathfinder.Path path = m.getNavigation().getPath();
            long ph = 0;
            if (path != null) {
                ph = mix(path.getNodeCount() * 31L + path.getNextNodeIndex());
                for (int k = 0; k < path.getNodeCount(); k++) {
                    Node node = path.getNode(k);
                    ph = mix(ph ^ ((long) node.x << 40 ^ (long) (node.y & 0xFFFFF) << 20 ^ (node.z & 0xFFFFF)));
                }
            }
            v[i++] = ph;
        } else {
            i += 2;
        }
        v[i++] = random(entityRandom(e));
        int bx = e.getBlockX(), by = e.getBlockY(), bz = e.getBlockZ();
        LevelChunk chunk = level.getChunkSource().getChunkNow(bx >> 4, bz >> 4);
        if (chunk != null) {
            v[i++] = net.minecraft.world.level.block.Block.getId(chunk.getBlockState(new net.minecraft.core.BlockPos(bx, by, bz)));
            v[i++] = net.minecraft.world.level.block.Block.getId(chunk.getBlockState(new net.minecraft.core.BlockPos(bx, by - 1, bz)));
        }
        long h = 0;
        for (int k = 0; k < v.length; k++) h = mix(h ^ v[k] + k);
        if (detail != null) {
            StringBuilder s = new StringBuilder(160).append("  e ").append(e.getId()).append(' ').append(e.getType().toShortString());
            String[] names = {"id", "type", "x", "y", "z", "dx", "dy", "dz", "yRot", "xRot", "head", "body", "health", "ground", "target", "path", "random", "block", "below"};
            for (int k = 2; k < names.length; k++) s.append(' ').append(names[k]).append('=').append(Long.toHexString(v[k]));
            detail.add(s.toString());
        }
        return h;
    }

    /** The entity's own random source (Entity.random, found by its type, so it works with every name mapping), or null. */
    private static RandomSource entityRandom(Entity e) {
        if (randomUnreadable) return null;
        try {
            if (entityRandom == null) {
                for (Field f : Entity.class.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && RandomSource.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        entityRandom = f;
                        break;
                    }
                }
                if (entityRandom == null) throw new NoSuchFieldException("RandomSource field of Entity");
            }
            return (RandomSource) entityRandom.get(e);
        } catch (Throwable t) {
            randomUnreadable = true;
            RustCore.LOG.warn("[ruby] ordered hash: entity random not readable, left out of the hash: {}", t.toString());
            return null;
        }
    }

    /** The state of a random source: its long, int, double and boolean fields and AtomicLongs, two levels deep, read without a draw. */
    private static long random(Object r) {
        if (r == null) return 0;
        // the three vanilla 48-bit sources draw the same numbers from the same seed and cached gaussian, whatever class
        // holds them (a checking subclass such as CheckedThreadLocalRandom, or the plain copy the regions use): hashed by that state alone,
        // so the same state gives the same hash. Other sources keep the full walk of their fields, class name included.
        Class<?> base = r instanceof net.minecraft.world.level.levelgen.SingleThreadedRandomSource ? net.minecraft.world.level.levelgen.SingleThreadedRandomSource.class
            : r instanceof net.minecraft.world.level.levelgen.ThreadSafeLegacyRandomSource ? net.minecraft.world.level.levelgen.ThreadSafeLegacyRandomSource.class
            : r instanceof net.minecraft.world.level.levelgen.LegacyRandomSource ? net.minecraft.world.level.levelgen.LegacyRandomSource.class : null;
        if (base == null) return state(r, 0, new IdentityHashMap<>());
        Map<Object, Boolean> seen = new IdentityHashMap<>();
        seen.put(r, Boolean.TRUE);
        long h = 0x4C43473438L; // "LCG48", one value for all three kinds
        try {
            for (Field f : base.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Class<?> t = f.getType();
                if (t == long.class) h = mix(h ^ f.getLong(r));
                else if (t == AtomicLong.class) h = mix(h ^ ((AtomicLong) f.get(r)).get());
                else if (t == net.minecraft.world.level.levelgen.MarsagliaPolarGaussian.class) h = mix(h ^ gaussian(f.get(r)));
            }
        } catch (Throwable t) {
            return h ^ 0x5EEDL;
        }
        return h;
    }

    /** The cached gaussian of a vanilla source (its double and boolean), without the class name or the link back to the source. */
    private static long gaussian(Object g) throws IllegalAccessException {
        if (g == null) return 0;
        long h = 0x47L;
        for (Field f : g.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            if (f.getType() == double.class) h = mix(h ^ Double.doubleToRawLongBits(f.getDouble(g)));
            else if (f.getType() == boolean.class) h = mix(h ^ (f.getBoolean(g) ? 1 : 2));
        }
        return h;
    }

    private static long state(Object o, int depth, Map<Object, Boolean> seen) {
        if (o == null || depth > 2 || seen.put(o, Boolean.TRUE) != null) return 0;
        long h = o.getClass().getName().hashCode();
        try {
            for (Field f : fields(o.getClass())) {
                Class<?> t = f.getType();
                if (t == long.class) h = mix(h ^ f.getLong(o));
                else if (t == int.class) h = mix(h ^ f.getInt(o));
                else if (t == double.class) h = mix(h ^ Double.doubleToRawLongBits(f.getDouble(o)));
                else if (t == boolean.class) h = mix(h ^ (f.getBoolean(o) ? 1 : 2));
                else if (t == AtomicLong.class) h = mix(h ^ ((AtomicLong) f.get(o)).get());
                else if (t == AtomicInteger.class) h = mix(h ^ ((AtomicInteger) f.get(o)).get());
                else if (!t.isPrimitive()) h = mix(h ^ state(f.get(o), depth + 1, seen));
            }
        } catch (Throwable t) {
            return h ^ 0x5EEDL;
        }
        return h;
    }

    private static List<Field> fields(Class<?> c) {
        return STATE.computeIfAbsent(c, k -> {
            List<Field> list = new ArrayList<>();
            for (Class<?> x = k; x != null && x != Object.class; x = x.getSuperclass()) {
                if (x.getName().startsWith("java.") && x != AtomicLong.class) break;
                for (Field f : x.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        list.add(f);
                    } catch (Throwable ignored) {
                        // Not readable in this module setup: left out.
                    }
                }
            }
            return list;
        });
    }

    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    static String hex(long v) {
        return String.format(Locale.ROOT, "%016x", v);
    }
}
