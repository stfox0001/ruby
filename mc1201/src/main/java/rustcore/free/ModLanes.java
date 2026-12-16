package rustcore.free;

import java.lang.invoke.MethodHandle;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import rustcore.scan.ScanPolicy;

/** Published before the first region starts. A lane belongs to shared state, not to the calling thread. */
public final class ModLanes {
    private ModLanes() {}

    private record Route(boolean server, Gate.Lane[] lanes) {}
    // A mod may implement tick in a base class or a default interface method.
    // Publish the cache and its lane identities together, once per scan.
    private static final class Routes extends ClassValue<Route> {
        final Map<String, Route> direct;

        Routes(Map<String, Route> direct) { this.direct = Map.copyOf(direct); }

        @Override protected Route computeValue(Class<?> type) {
            Set<Gate.Lane> lanes = new java.util.LinkedHashSet<>();
            boolean server = false;
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                Route route = direct.get(c.getName());
                if (route != null) {
                    server |= route.server;
                    java.util.Collections.addAll(lanes, route.lanes);
                }
                for (Class<?> itf : c.getInterfaces()) {
                    Route inherited = get(itf);
                    server |= inherited.server;
                    java.util.Collections.addAll(lanes, inherited.lanes);
                }
            }
            return new Route(server, lanes.toArray(Gate.Lane[]::new));
        }
    }

    /**
     * -Druby.free.modLaneShort (default true). A region thread holds a mod lane (scan check 5, item 18) as item 23 holds a
     * saved data lane: given back at the end of the entity, block entity or scheduled tick that took it once another region waits and the
     * slice (-Druby.free.savedDataSliceUs) is used up. false: held to the unit's end, as in an earlier version. On the cloud adastra
     * group test the ad_astra lane held for whole units cost 154 s of waits per 33 s and dropped every group to 8 to 11 TPS.
     */
    static final boolean SHORT = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.modLaneShort")));

    private static volatile Routes routes = new Routes(Map.of());
    private static Map<String, Set<String>> installed;

    public static synchronized void install(Map<String, Set<String>> plan) {
        if (installed == plan) return;
        Map<String, Gate.Lane> lanes = new HashMap<>();
        Map<String, Route> next = new HashMap<>();
        plan.forEach((cls, mods) -> {
            String name = cls.replace('/', '.');
            next.put(name, new Route(mods.contains(ScanPolicy.SERVER),
                    mods.stream().filter(mod -> !mod.equals(ScanPolicy.SERVER))
                            .map(mod -> lanes.computeIfAbsent(mod, m -> new Gate.Lane(m, SHORT))).toArray(Gate.Lane[]::new)));
        });
        routes = new Routes(next);
        installed = plan;
        Map<String, Integer> classes = new java.util.TreeMap<>();
        plan.forEach((cls, ls) -> ls.forEach(l -> { if (!l.equals(ScanPolicy.SERVER)) classes.merge(l, 1, Integer::sum); }));
        laneClasses = classes;
        NAMES = lanes.values().stream().map(l -> l.name).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static volatile Map<String, Integer> laneClasses = Map.of();
    /** defaults-perf: Gate names ("lane " + name) of the installed mod lanes, for the wait report. */
    static volatile Set<String> NAMES = Set.of();

    /** defaults-perf (work 9, item 18): one start line: each mod lane and how many classes take it. */
    public static String describe() {
        Map<String, Integer> c = laneClasses;
        if (c.isEmpty()) return "mod lanes: none (no scan check 5 lane is needed)";
        StringBuilder b = new StringBuilder("mod lanes: ").append(c.size()).append(SCOPED ? " (merged mod methods give them back on return)" : "")
                .append(", waits are reported every 10 s as \"mod lane waits\" (-Druby.report=on):");
        c.forEach((lane, n) -> b.append(' ').append(lane).append('(').append(n).append(n == 1 ? " class)" : " classes)"));
        return b.toString();
    }

    public static boolean levelCallbacks() {
        return callbacks;
    }

    static volatile boolean callbacks;

    /** Only complete, replayable ticks can move to the window. Never wait for a
     * server task from a region unit, and never retry a partially executed tick. */
    public static boolean needsServer(Object task) {
        return serverRoute(task) && Threads.regionThread() != null;
    }

    static boolean serverRoute(Object task) { return routes.get(task.getClass()).server; }

    public static void enqueue(Runnable task) {
        Global g = Global.current();
        if (Lockstep.on() && Threads.onRegionThread()) g.round.handOff(task);
        else g.queue.add(new net.minecraft.server.TickTask(g.server.getTickCount(), task));
    }

    public static void work(Object task) {
        if (task != null) enter(routes.get(task.getClass()).lanes);
    }

    /** Called from merged mod methods, and from the region tick for direct mod overrides. */
    public static void enter(String owner) {
        Route route = routes.direct.get(owner);
        if (route != null) enter(route.lanes);
    }

    /**
     * defaults-perf (work 9, item 18): -Druby.free.modLaneScoped (default true). A merged mod method that returns nothing or a primitive
     * gives the lanes it took back when it returns (ModRewrite puts {@link #leave} before every return and in a catch-all), instead of
     * holding them to the end of the entity or the unit. The shared state it reached is not handed out of the method (no reference returned),
     * so nothing of it is used after the return. On an Ad Astra group test the gravity and oxygen mixins of every living entity, also
     * the armor stands of the slow region D (2.5 ms each), held the ad_astra lane for the whole entity tick, so every region queued behind
     * region D. false: as integrate-8 (held to the entity's end).
     */
    public static final boolean SCOPED = !"false".equals(System.getProperty(rustcore.RubyProperties.key("ruby.free.modLaneScoped")));

    /** Called first in merged mod methods that return nothing or a primitive; the result goes to {@link #leave} at every exit. */
    public static int scope(String owner) {
        Route route = routes.direct.get(owner);
        if (route == null || route.lanes.length == 0) return 0;
        if (!SCOPED) {
            enter(route.lanes);
            return 0;
        }
        RegionThread t = Threads.regionThread();
        if (t == null) {
            enter(route.lanes);
            return 0;
        }
        Ctx c = t.gateCtx();
        if (!c.inUnit) return 0;
        boolean cell = t.inCell();
        if (cell) t.borrow(c, rustcore.region.Why.FREE);
        int base = t.scopedTop;
        try {
            if (c.held.contains(t.gate.stopRes())) return 0;
            for (Gate.Lane lane : route.lanes) {
                if (c.held.contains(lane)) continue;
                if (Isolate.ON) t.markWide();
                t.gate.lane(c, lane, true);
                if (t.scopedTop == t.scoped.length) t.scoped = java.util.Arrays.copyOf(t.scoped, t.scoped.length * 2);
                t.scoped[t.scopedTop++] = lane;
            }
        } finally {
            if (cell) t.giveBack(c);
        }
        if (t.scopedTop == base) return 0;
        int d = t.scopeDepth;
        if (d == t.scopeBase.length) {
            t.scopeBase = java.util.Arrays.copyOf(t.scopeBase, d * 2);
            t.scopeGen = java.util.Arrays.copyOf(t.scopeGen, d * 2);
            t.scopeCtx = java.util.Arrays.copyOf(t.scopeCtx, d * 2);
        }
        t.scopeBase[d] = base;
        t.scopeGen[d] = c.releaseGen;
        t.scopeCtx[d] = c;
        t.scopeDepth = d + 1;
        return d + 1;
    }

    /** The lanes {@link #scope} took for this call go back (and those of inner calls that never got here). */
    public static void leave(int token) {
        if (token <= 0 || !(Thread.currentThread() instanceof RegionThread t) || token > t.scopeDepth) return;
        for (int d = t.scopeDepth - 1; d >= token - 1; d--) {
            int base = t.scopeBase[d];
            t.gate.releaseScoped(t.scopeCtx[d], t.scoped, base, t.scopedTop, t.scopeGen[d]);
            java.util.Arrays.fill(t.scoped, base, t.scopedTop, null);
            t.scopedTop = base;
            t.scopeCtx[d] = null;
        }
        t.scopeDepth = token - 1;
    }

    private static void enter(Gate.Lane[] lanes) {
        if (lanes.length == 0) return;
        RegionThread t = Threads.regionThread();
        if (t == null) {
            Global g = Global.current();
            if (g != null && Thread.currentThread() == g.thread && !g.windowOpen)
                for (Gate.Lane lane : lanes) g.gate.serverLane(lane, Threads.laneServe(g, lane)); // wait
            return;
        }
        Ctx c = t.gateCtx();
        if (!c.inUnit) return;
        boolean cell = t.inCell();
        if (cell) t.borrow(c, rustcore.region.Why.FREE);
        try {
            if (c.held.contains(t.gate.stopRes())) return;
            for (Gate.Lane lane : lanes) {
                if (c.held.contains(lane)) continue;
                if (Isolate.ON) t.markWide();
                t.gate.lane(c, lane);
            }
        } finally {
            if (cell) t.giveBack(c);
        }
    }

    private static RegionData local(Object level) {
        RegionThread t = Threads.regionThread();
        if (t != null && t.inCell()) rustcore.region.FreeCells.holdForFree(rustcore.region.Why.FREE);
        RegionData d = RegionData.current();
        return d != null && d.fl.level == level ? d : null;
    }

    public static Object wire(Object level, Object original) {
        RegionData d = local(level);
        if (d == null || original == null) return original;
        if (d.modWire == null) {
            try {
                Class<?> type = original.getClass();
                var constructor = type.getConstructor(type);
                d.modWire = constructor.isSynthetic() ? constructor.newInstance(original) : original;
            } catch (ReflectiveOperationException | LinkageError e) {
                // Unsupported version: the mixin entry already took the shared lane.
                d.modWire = original;
            }
        }
        return d.modWire;
    }

    // A constant setter handle is resolved in the transformed owner, including for private fields.
    // A region write never leaks into the original field used by the server window.
    public static void put(Object level, Object value, String key, MethodHandle original) throws Throwable {
        RegionData d = local(level);
        if (d == null) original.invoke(level, value);
        else d.modScratch.put(key, value);
    }

    public static Object get(Object level, Object original, String key) {
        RegionData d = local(level);
        return d == null ? original : d.modScratch.getOrDefault(key, original);
    }
}
