package rustcore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.border.BorderStatus;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import rustcore.mixin.NodeEvaluatorAccess;
import rustcore.mixin.RegionAccess;
import rustcore.ordered.Kind;
import rustcore.ordered.Ordered;
import rustcore.ordered.OrderedFlag;
import rustcore.ordered.PathSpec;
import sun.misc.Unsafe;

/** Runs PathFinder searches in Rust for plain walking mobs, falling back to vanilla without side effects.
 * Optional ordered-parallel modes allow per-thread region searches and validated speculative answers under trust checks. */
public final class PathSearch {
    private static final int MAX_CHUNKS = PathRequest.MAX_CHUNKS, MAX_PATH = 4096, MAX_READS = 4096, NODE = 44, REQUEST = PathRequest.SIZE;
    private static final int MISSING = -2, JAVA = -3;
    private static final Unsafe U = SettledFluids.UNSAFE;
    private static final PathType[] TYPES = PathType.values();
    /** Kind path of ordered parallel: free region threads search too (plan 4.2). False unless -Druby.ordered=on|audit. */
    private static final boolean REGIONS = OrderedFlag.kind(Kind.PATH);
    private static final boolean SPEC = OrderedFlag.kind(Kind.PATHSPEC);
    private static final boolean SHARED = REGIONS || SPEC;

    private static Thread serverThread;
    private static volatile Mode mode = Mode.OFF;
    private static boolean possible;
    private static boolean reloaded;

    /** Per-thread native buffers and counters; each thread writes only its own instance. */
    static final class Scratch {
        final long request, columns, out, reads;
        int answer;
        Path shadow;
        long shadowStart;
        Trust trust;
        boolean spec;
        long asked, answered, checked, different, audited, stale, restarts, nodes, rustNanos, javaNanos, longestRust, longestJava;

        Scratch() {
            ALL.add(this);
            request = U.allocateMemory(REQUEST);
            columns = U.allocateMemory(8L * MAX_CHUNKS);
            out = U.allocateMemory((long) NODE * MAX_PATH);
            reads = U.allocateMemory(8 + 16L * MAX_READS);
        }
    }

    private static Scratch server;
    private static final ThreadLocal<Scratch> REGION = SHARED ? ThreadLocal.withInitial(Scratch::new) : null;

    /** Trust is tracked per dimension, mob class, and evaluator switches since mods may alter rules per dimension. */
    private record Sort(ResourceKey<Level> dimension, Class<?> mob, int switches) {}

    private static final class Trust {
        int equal, uses;
    }

    private static final Map<Sort, Trust> TRUST = SHARED ? new ConcurrentHashMap<>() : new HashMap<>();
    private static final Set<Class<?>> WRONG = SHARED ? ConcurrentHashMap.newKeySet() : new HashSet<>();
    private static int needed, every;

    private static final List<Scratch> ALL = new CopyOnWriteArrayList<>();
    private static final Map<String, Integer> REFUSED = SHARED ? new ConcurrentHashMap<>() : new HashMap<>();
    private static long lastReport = System.nanoTime(), reportedAsked;
    private static final ShadowBudget BUDGET = new ShadowBudget("paths");

    private PathSearch() {}

    static boolean onServerThread() {
        return Thread.currentThread() == serverThread;
    }

    static boolean ready() {
        return mode != Mode.OFF && possible;
    }

    private static Scratch own() {
        if (onServerThread()) return server;
        if (REGIONS && rustcore.free.Threads.onRegionThread()) return REGION.get();
        return null;
    }

    static boolean otherThread() {
        Thread server = serverThread;
        return server != null && server != Thread.currentThread();
    }

    static void start(Thread thread) {
        serverThread = thread;
        reloaded = false;
        if (!Platform.get().dedicatedServer()) {
            possible = false;
            lanChecked = false;
            PathGates.lanOpen = false;
        }
        use(Mode.feature("path"));
    }

    private static boolean lanChecked;

    /** Enables Rust path search on integrated servers once opened to LAN (which disables pausing). */
    static void lanCheck(net.minecraft.server.MinecraftServer server) {
        if (lanChecked || server.isDedicatedServer() || !server.isPublished()) return;
        lanChecked = true;
        PathGates.lanOpen = true;
        RustCore.LOG.info("[ruby] world opened to LAN: the path search starts as on a dedicated server");
        if (mode == Mode.OFF && !possible) use(Mode.feature("path"));
    }

    static void stop() {
        mode = Mode.OFF;
        serverThread = null;
    }

    static int use(Mode wanted) {
        report(true);
        if (wanted == Mode.JAVA) wanted = Mode.OFF;
        if (wanted != Mode.OFF && !possible) possible = prepare();
        mode = possible ? wanted : Mode.OFF;
        RustCore.LOG.info("[ruby] path mode {}", mode);
        return mode == wanted ? 1 : 0;
    }

    private static boolean prepare() {
        String problem = U == null ? "no Unsafe" : NativeLib.load();
        if (problem == null) {
            try {
                // The 1.21.1 layout; an older library has only the 1.20.1 rules and lacks the function.
                if (NativeLib.pathRequestSize1211() != REQUEST) problem = "wrong request size";
            } catch (UnsatisfiedLinkError e) {
                problem = "the library has no 1.21.1 path rules";
            }
        }
        if (problem != null) {
            RustCore.LOG.warn("[ruby] no path search in Rust: {}", problem);
            return false;
        }
        List<String> problems = PathGates.problems();
        RustCore.LOG.info("[ruby] path rules: {} unknown", problems.size());
        problems.forEach(p -> RustCore.LOG.warn("[ruby] no path search in Rust: {}", p));
        if (!problems.isEmpty()) return false;
        // The tables stay ready for the slabs of ordered parallel (LookBatch), which need no path rules.
        if (!PathGates.RUST_RULES) RustCore.LOG.info("[ruby] path search stays in Java on this version: PathGates.RUST_RULES is off");
        // A client opens several worlds in one run: the server thread's buffers of an earlier world are used again, not made anew.
        if (server == null) server = new Scratch();
        PathTable.clear();
        if (!PathColumn.changesAreSeen()) {
            RustCore.LOG.warn("[ruby] no path search in Rust: block changes are not seen");
            return false;
        }
        List<String> unread = PathGates.UNREAD;
        RustCore.LOG.info("[ruby] path rules: {} not read before", unread.size());
        unread.forEach(p -> RustCore.LOG.info("[ruby] path rule not read before: {}", p));
        if (!unread.isEmpty() && Boolean.getBoolean(rustcore.RubyProperties.key("ruby.strict"))) return false;
        needed = unread.isEmpty() ? 10 : 50;
        every = unread.isEmpty() ? 256 : 32;
        return true;
    }

    static void tagsChanged() {
        // Radium does not recount loaded sections after tag reload, so its danger shortcut can go stale.
        reloaded = true;
        if (possible) PathTable.clear();
    }

    static void tick() {
        if (possible) PathColumn.freeUnused();
        report(false);
    }

    /** Runs the native path search; returns null to fall back to vanilla (or to shadow-compare in end()). */
    public static Path begin(PathFinder finder, NodeEvaluator evaluator, int maxNodes, Node start, Map<Target, BlockPos> targets, float range, int reach, float multiplier) {
        if (mode == Mode.OFF) return null;
        // With RUST_RULES off the original search always runs.
        if (!PathGates.RUST_RULES) return null;
        Scratch s = SHARED ? own() : onServerThread() ? server : null;
        if (s == null) return null;
        boolean region = SHARED && s != server;
        s.shadow = null;
        s.trust = null;
        // Must stay after clearing shadow/trust so end() never compares a stale result.
        if (region && !Ordered.kindOn(Kind.PATH)) return null;
        if (mode == Mode.SHADOW && (region || !BUDGET.allow())) return null;
        s.asked++;
        long begin = System.nanoTime();
        Path path = null;
        try {
            String reason = search(s, finder, evaluator, (int) ((float) maxNodes * multiplier), start, targets, range, reach);
            if (reason == null) path = build(s, targets.values().iterator().next());
            else REFUSED.merge(reason, 1, Integer::sum);
        } catch (Throwable e) {
            if (REFUSED.merge("error " + e, 1, Integer::sum) == 1) RustCore.LOG.error("[ruby] path search failed", e);
        }
        long now = System.nanoTime();
        if (mode == Mode.SHADOW) BUDGET.spent(begin);
        s.rustNanos += now - begin;
        s.longestRust = Math.max(s.longestRust, now - begin);
        if (path != null) s.answered++;
        if (path == null) return null;
        if (mode != Mode.SHADOW && !(SHARED && OrderedFlag.AUDIT && (region || s.spec)) && trusted(s.trust)) return path;
        s.checked++;
        s.shadow = path;
        s.shadowStart = now;
        return null;
    }

    private static boolean trusted(Trust trust) {
        if (!SHARED) return trust.equal >= needed && ++trust.uses % every != 0;
        synchronized (trust) {
            return trust.equal >= needed && ++trust.uses % every != 0;
        }
    }

    /** Compares the vanilla path result against the shadow Rust result and updates trust. */
    public static void end(NodeEvaluator evaluator, Path original) {
        Scratch s = SHARED ? own() : onServerThread() ? server : null;
        if (s == null || s.shadow == null) return;
        Path path = s.shadow;
        s.shadow = null;
        Trust trust = s.trust;
        long shadowStart = s.shadowStart;
        long time = System.nanoTime() - shadowStart;
        s.javaNanos += time;
        s.longestJava = Math.max(s.longestJava, time);
        String difference = compare(path, original);
        if (difference == null) {
            if (!SHARED) trust.equal++;
            else synchronized (trust) {
                trust.equal++;
            }
            return;
        }
        Mob mob = ((NodeEvaluatorAccess) evaluator).rustcore$mob();
        if (s.different++ < 20) RustCore.LOG.warn("[ruby] path mismatch for {}: {}", mob, difference);
        if (mode == Mode.SHADOW) return;
        WRONG.add(mob.getClass());
        RustCore.LOG.warn("[ruby] {} uses the original path search from now on", mob.getClass().getName());
        if (WRONG.size() < 3) return;
        mode = Mode.OFF;
        RustCore.LOG.warn("[ruby] path search in Rust switched off: it does not fit these mods");
    }

    private static String compare(Path a, Path b) {
        if (b == null) return "no original";
        if (a.getNodeCount() != b.getNodeCount() || a.canReach() != b.canReach() || a.getTarget() != b.getTarget() || differ(a.getDistToTarget(), b.getDistToTarget())) {
            return a.getNodeCount() + " nodes " + a + " instead of " + b.getNodeCount() + " nodes " + b;
        }
        for (int i = 0; i < a.getNodeCount(); i++) {
            Node m = a.getNode(i), n = b.getNode(i);
            if (m.x != n.x || m.y != n.y || m.z != n.z || m.type != n.type || m.heapIdx != n.heapIdx || m.closed != n.closed
                || differ(m.g, n.g) || differ(m.h, n.h) || differ(m.f, n.f) || differ(m.walkedDistance, n.walkedDistance) || differ(m.costMalus, n.costMalus)
                || !Objects.equals(m.cameFrom, n.cameFrom)) {
                return "node " + i + " of " + a.getNodeCount() + ": " + describe(m) + " instead of " + describe(n);
            }
        }
        return null;
    }

    private static boolean differ(float a, float b) {
        return Float.floatToRawIntBits(a) != Float.floatToRawIntBits(b);
    }

    private static String describe(Node n) {
        return n + " " + n.type + " heap " + n.heapIdx + " closed " + n.closed + " g " + n.g + " h " + n.h + " f " + n.f + " walked " + n.walkedDistance + " malus " + n.costMalus;
    }

    /** Populates native buffers on success; returns null or a refusal reason for Java fallback. */
    private static String search(Scratch s, PathFinder finder, NodeEvaluator evaluator, int limit, Node start, Map<Target, BlockPos> targets, float range, int reach) throws Throwable {
        if (finder.getClass() != PathFinder.class) return "finder " + finder.getClass().getName();
        if (evaluator.getClass() != WalkNodeEvaluator.class) return "evaluator " + evaluator.getClass().getSimpleName();
        if (targets.size() != 1) return "several targets";
        if (PathGates.scriptsListen()) return "scripts for fluids";
        NodeEvaluatorAccess access = (NodeEvaluatorAccess) evaluator;
        Mob mob = access.rustcore$mob();
        if (!PathGates.plainMob(mob)) return "mob " + mob.getClass().getName();
        if (PathGates.standsOnFluid(mob)) return "stands on fluids";
        if (!(mob.level() instanceof ServerLevel level) || level.isDebug()) return "level";
        if (WRONG.contains(mob.getClass())) return "differed before";
        s.spec = false;
        Trust trust = s.trust = TRUST.computeIfAbsent(new Sort(level.dimension(), mob.getClass(), PathGates.switches(evaluator)), k -> new Trust());
        boolean skipNeighbours = PathGates.skipsNeighbours(mob);
        if (reloaded && PathGates.radiumCounts && !skipNeighbours) return "reloaded";

        AABB box = mob.getBoundingBox();
        if (box.getClass() != AABB.class) return "own kind of box";
        WorldBorder border = level.getWorldBorder();
        double room = 2 * Math.max(1, Math.max(box.getXsize(), Math.max(box.getZsize(), mob.getBbWidth()))) + 16;
        if (border.getStatus() != BorderStatus.STATIONARY || border.getDistanceToBorder(mob) < room) return "world border";

        PathfindingContext context = access.rustcore$context();
        if (context == null || context.getClass() != PathfindingContext.class) return "context " + (context == null ? null : context.getClass().getName());
        if (!(context.level() instanceof PathNavigationRegion region) || region.getClass() != PathNavigationRegion.class) return "region " + context.level().getClass().getName();
        ChunkAccess[][] chunks = ((RegionAccess) region).rustcore$chunks();
        int firstX = ((RegionAccess) region).rustcore$x(), firstZ = ((RegionAccess) region).rustcore$z();
        int sections = level.getSectionsCount(), width = chunks.length, depth = chunks[0].length;
        if (width * depth > MAX_CHUNKS) return "large region";
        PathColumn.takeOthersChanges();
        String columnsProblem = PathRequest.columns(s.columns, chunks, sections, null);
        if (columnsProblem != null) return columnsProblem;

        Target target = targets.keySet().iterator().next();
        String written = PathRequest.write(s.request, mob, evaluator, level, region, skipNeighbours, range, reach, limit, start, target);
        if (written != null) return written;
        // Kind pathspec: a predicted answer for exactly this request, if its reads still hold (plan 5.3).
        if (SPEC && (s.answer = PathSpec.use(mob, s.request, s.out, s.reads)) > 0) {
            if (current(s, chunks, depth)) {
                s.spec = true;
                PathSpec.hit();
                return null;
            }
            PathSpec.changed();
        }

        while (true) {
            int answer = s.answer = NativeLib.path(s.request, PathTable.address, PathTable.size(), s.columns, width * depth, s.out, s.reads);
            if (answer == MISSING) {
                if (!refresh(chunks, U.getInt(s.out) - firstX, U.getInt(s.out + 4), U.getInt(s.out + 8) - firstZ)) return "table is full";
            } else if (answer == JAVA) {
                int why = U.getInt(s.out);
                // -6: a type in the level's PathTypeCache that its block no longer has (PathTypeMirror).
                return why == -6 ? "old path type in the cache" : why < 0 ? "code " + why : "block " + PathTable.state(why);
            } else if (answer <= 0) {
                return "error " + answer;
            } else if (current(s, chunks, depth)) {
                if (mode == Mode.SHADOW && s.asked % 16 == 0) audit(s, chunks, depth);
                return null;
            }
            s.restarts++;
        }
    }

    private static boolean refresh(ChunkAccess[][] chunks, int x, int section, int z) {
        for (int i = Math.max(0, x - 1); i <= Math.min(chunks.length - 1, x + 1); i++) {
            for (int j = Math.max(0, z - 1); j <= Math.min(chunks[i].length - 1, z + 1); j++) {
                if (chunks[i][j] instanceof LevelChunk c && !PathColumn.of(c, c.getSectionsCount()).refresh(c, section)) return false;
            }
        }
        return true;
    }

    /** Verifies every section read during the native search is still at the same version. */
    private static boolean current(Scratch s, ChunkAccess[][] chunks, int depth) {
        long reads = s.reads;
        long count = U.getLong(reads);
        for (long at = reads + 8, end = at + 16 * count; at < end; at += 16) {
            int column = U.getInt(at);
            long version = U.getLong(at + 8);
            ChunkAccess chunk = chunks[column / depth][column % depth];
            if (version == 0 ? chunk != null : !(chunk instanceof LevelChunk c) || !PathColumn.of(c, c.getSectionsCount()).current(c, U.getInt(at + 4), version)) return false;
        }
        return true;
    }

    private static void audit(Scratch s, ChunkAccess[][] chunks, int depth) {
        long reads = s.reads;
        long count = U.getLong(reads);
        for (long at = reads + 8, end = at + 16 * count; at < end; at += 16) {
            int column = U.getInt(at);
            if (!(chunks[column / depth][column % depth] instanceof LevelChunk c)) continue;
            s.audited++;
            if (!PathColumn.of(c, c.getSectionsCount()).honest(c, U.getInt(at + 4))) s.stale++;
        }
    }

    private static Path build(Scratch s, BlockPos target) {
        int answer = s.answer;
        long out = s.out;
        int count = answer & 0xFFFF;
        List<Node> list = new ArrayList<>(count);
        Node last = null;
        for (int i = 0; i < count; i++) {
            long at = out + (long) NODE * i;
            Node node = new Node(U.getInt(at), U.getInt(at + 4), U.getInt(at + 8));
            node.type = TYPES[U.getInt(at + 12)];
            node.heapIdx = U.getInt(at + 16);
            node.closed = U.getInt(at + 20) != 0;
            node.g = U.getFloat(at + 24);
            node.h = U.getFloat(at + 28);
            node.f = U.getFloat(at + 32);
            node.walkedDistance = U.getFloat(at + 36);
            node.costMalus = U.getFloat(at + 40);
            node.cameFrom = last;
            list.add(node);
            last = node;
        }
        s.nodes += count;
        return new Path(list, target, (answer & 0x10000) != 0);
    }

    static void report(boolean force) {
        long now = System.nanoTime();
        long asked = 0, answered = 0, checked = 0, different = 0, audited = 0, stale = 0, restarts = 0, nodes = 0, rustNanos = 0, javaNanos = 0, longestRust = 0, longestJava = 0;
        for (Scratch s : ALL) {
            asked += s.asked;
            answered += s.answered;
            checked += s.checked;
            different += s.different;
            audited += s.audited;
            stale += s.stale;
            restarts += s.restarts;
            nodes += s.nodes;
            rustNanos += s.rustNanos;
            javaNanos += s.javaNanos;
            longestRust = Math.max(longestRust, s.longestRust);
            longestJava = Math.max(longestJava, s.longestJava);
        }
        if (asked == reportedAsked || !force && now - lastReport < 10_000_000_000L) return;
        lastReport = now;
        reportedAsked = asked;
        RustCore.LOG.info("[ruby] path {} asked={} answered={} checked={} different={} audited={} stale={} rust={}ms (longest {}) java={}ms (longest {}) nodes={} restarts={} states={} filled={} chunks={} elsewhere={}",
            mode, asked, answered, checked, different, audited, stale, rustNanos / 1_000_000, longestRust / 1_000_000.0, javaNanos / 1_000_000, longestJava / 1_000_000.0, nodes, restarts, PathTable.size(),
            PathColumn.filled(), PathColumn.alive(), PathColumn.elsewhere());
        if (mode == Mode.SHADOW) RustCore.LOG.info("[ruby] path SHADOW {}", BUDGET);
        if (SPEC) RustCore.LOG.info("[ruby] path {}", PathSpec.report());
        REFUSED.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(force ? 40 : 4)
            .forEach(e -> RustCore.LOG.info("[ruby] path refused {} x {}", e.getValue(), e.getKey()));
    }
}
