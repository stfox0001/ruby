package rustcore.free;

import static rustcore.free.ModelTest.check;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The late install of free regions (mc1201 rustcore.free.LateStart, Global.activateIfReady). A world runs serially, as the original, for K
 * ticks; then everything it holds goes into VOID on VOID's fresh clock (the game time at the install) and every loaded section is added
 * through Land, whose moves bring it from VOID into the regions, as FreeLevel.added does. After that the regions tick in turn. Compared with
 * the same world run serially to the end and with a run that had regions from tick 0:
 * <ul>
 * <li>right after the install every thing and every scheduled tick sits in exactly one holder, with its trigger unchanged (VOID's clock and
 * the regions' clocks equal the game time then, so nothing shifts);
 * <li>every scheduled tick fires exactly once and at the same game time in all three runs, also across a later unload and reload of a
 * section, a section unloaded before the install and loaded after it, and a section loaded for the first time after it.
 * </ul>
 * {@link #lazyStep}: a chunk step queued before the server's loop exists (Global.wrap decides when the body runs) runs as a step once the
 * region threads run, and the violation counters see none; the same body run plainly is counted (the counters work).
 */
final class LateStartTest {
    private static final int GRID = 40, SECTIONS = 60, MAX_DELAY = 40;

    private LateStartTest() {}

    static void run() throws Exception {
        for (long seed = 1; seed <= 5; seed++) {
            for (int k : new int[] {0, 1, 37, 150}) world(seed, k, 300);
        }
        lazyStep();
    }

    /** One scheduled tick: id, trigger on the clock of whoever holds it now. */
    private record T(long id, long trigger) {}

    /** The world's script, the same for all runs: which sections are loaded, when one unloads and reloads, and how ticks breed. */
    private static final class Script {
        final List<Long> initial = new ArrayList<>();
        final Map<Long, List<T>> initialTicks = new HashMap<>();
        final Map<Long, List<Long>> initialThings = new HashMap<>();
        final TreeMap<Integer, long[]> events = new TreeMap<>();
        long nextThing = 1;

        Script(long seed, int ticks) {
            Random r = new Random(seed);
            Set<Long> used = new HashSet<>();
            while (initial.size() < SECTIONS) {
                long s = Land.key(r.nextInt(GRID), r.nextInt(GRID));
                if (!used.add(s)) continue;
                initial.add(s);
                List<T> ts = new ArrayList<>();
                for (int i = 0, n = r.nextInt(4); i < n; i++) ts.add(new T(mix(s * 31 + i), 1 + r.nextInt(MAX_DELAY)));
                initialTicks.put(s, ts);
                List<Long> th = new ArrayList<>();
                for (int i = 0, n = r.nextInt(3); i < n; i++) th.add(nextThing++);
                initialThings.put(s, th);
            }
            // Unload and reload of loaded sections at random times (each section at most once); a new section at a random time.
            // Event: {kind, section}.
            Set<Long> moving = new HashSet<>();
            for (int i = 0; i < 8; i++) {
                long s = initial.get(r.nextInt(initial.size()));
                if (!moving.add(s)) continue;
                int at = 1 + r.nextInt(ticks - 20);
                if (events.containsKey(at) || events.containsKey(at + 5 + i)) continue;
                events.put(at, new long[] {0, s});
                events.put(at + 5 + i, new long[] {1, s});
            }
            for (int i = 0; i < 4; i++) {
                long s;
                do {
                    s = Land.key(r.nextInt(GRID), r.nextInt(GRID));
                } while (used.contains(s));
                used.add(s);
                int at = 1 + r.nextInt(ticks - 1);
                if (!events.containsKey(at)) events.put(at, new long[] {2, s});
            }
        }

        /** A fired tick with an even id schedules its child, with a delay that only depends on the parent. */
        static T child(T parent, long now) {
            if ((parent.id & 1) != 0) return null;
            return new T(mix(parent.id), now + 1 + (int) Math.floorMod(parent.id, MAX_DELAY));
        }
    }

    static long mix(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** The original: one clock (game time), every loaded section ticks once per tick in section order; unloaded ones keep delays. */
    private static final class Serial {
        final TreeMap<Long, List<T>> ticks = new TreeMap<>();
        final TreeMap<Long, List<Long>> things = new TreeMap<>();
        /** Unloaded sections: delays, as LevelChunkTicks saves them (the disk). */
        final Map<Long, List<T>> disk = new HashMap<>();
        final Map<Long, List<Long>> diskThings = new HashMap<>();
        final Map<Long, Long> fired = new HashMap<>();
        long doubles;
        long time;

        void tick(long now, Map<Long, Long> fired) {
            time = now;
            for (Map.Entry<Long, List<T>> e : ticks.entrySet()) {
                List<T> due = new ArrayList<>(), keep = new ArrayList<>();
                for (T t : e.getValue()) (t.trigger <= now ? due : keep).add(t);
                due.sort((a, b) -> Long.compare(a.trigger, b.trigger));
                for (T t : due) {
                    if (fired.put(t.id, now) != null) doubles++;
                    T c = Script.child(t, now);
                    if (c != null) keep.add(c);
                }
                e.setValue(keep);
            }
        }

        void unload(long s) {
            List<T> d = new ArrayList<>();
            for (T t : ticks.remove(s)) d.add(new T(t.id, t.trigger - time));
            disk.put(s, d);
            diskThings.put(s, things.remove(s));
        }

        void load(long s, List<T> fresh, List<Long> freshThings) {
            List<T> l = new ArrayList<>();
            List<T> d = disk.remove(s);
            if (d != null) for (T t : d) l.add(new T(t.id, time + t.trigger));
            if (fresh != null) for (T t : fresh) l.add(new T(t.id, time + t.trigger));
            ticks.put(s, l);
            List<Long> th = diskThings.remove(s);
            things.put(s, th != null ? th : freshThings != null ? new ArrayList<>(freshThings) : new ArrayList<>());
        }
    }

    /** The regions: Land with VOID; Moves bring what VOID kept for a section into the region (FreeLevel.added), shifted between clocks. */
    private static final class Regions {
        final Steps steps = new Steps();
        final Gate gate;
        final Clock clock;
        final Land land;
        /** What VOID keeps per section, on VOID's clock (the install moved the world here; FreeLevel's VOID RegionData). */
        final Map<Long, List<T>> voidTicks = new HashMap<>();
        final Map<Long, List<Long>> voidThings = new HashMap<>();
        /** Sections unloaded before regions existed: their delays on the disk. */
        final Map<Long, List<T>> disk = new HashMap<>();
        final Map<Long, List<Long>> diskThings = new HashMap<>();
        long doubles;

        Regions(long time) {
            steps.serverIs(Thread.currentThread());
            gate = new Gate(steps);
            clock = new Clock(time, (int) time);
            land = new Land(gate, clock, () -> {
                throw new IllegalStateException("no region thread to wait for");
            });
            land.moves = new Land.Moves() {
                @Override
                public void added(long section, Region to) {
                    Part p = to.parts.get(section);
                    List<T> ts = voidTicks.remove(section);
                    if (ts != null) for (T t : ts) p.schedule(t.id, Clock.shift(t.trigger, land.VOID.clock, to.clock), to.clock, null);
                    List<Long> th = voidThings.remove(section);
                    if (th != null) p.things.addAll(th);
                }
            };
        }

        /** A section loads: land, then what the disk has for it (as LevelChunkTicks.unpack on the owner's clock), or a fresh section. */
        void load(long s, List<T> fresh, List<Long> freshThings) {
            land.add(s);
            Region r = land.owner(s);
            Part p = r.parts.get(s);
            List<T> d = disk.remove(s);
            if (d != null) for (T t : d) p.schedule(t.id, Clock.unpack(t.trigger, r.clock), r.clock, null);
            if (fresh != null) for (T t : fresh) p.schedule(t.id, Clock.unpack(t.trigger, r.clock), r.clock, null);
            List<Long> th = diskThings.remove(s);
            if (th != null) p.things.addAll(th);
            else if (freshThings != null && p.things.isEmpty()) p.things.addAll(freshThings);
        }

        /** Mode turn: the shared clock is the game time, then each region ticks once. */
        void tick(long now, Map<Long, Long> fired) {
            clock.sync(now, (int) now);
            for (Region r : land.regions()) {
                clock.tick(r.clock, 0.0);
                for (Map.Entry<Long, Part> e : r.parts.entrySet()) {
                    for (Part.Tick t : e.getValue().due(r.clock)) {
                        if (fired.put(t.id, now) != null) doubles++;
                        T c = Script.child(new T(t.id, 0), r.clock.shown());
                        if (c != null) e.getValue().schedule(c.id, Clock.schedule(r.clock.shown(), c.trigger, r.clock), r.clock, null);
                    }
                }
            }
        }
    }

    private static void world(long seed, int k, int ticks) {
        Script script = new Script(seed, ticks);
        String name = "late seed=" + seed + " K=" + k;
        // 1. The original, to the end.
        Map<Long, Long> ref = new HashMap<>();
        Serial a = new Serial();
        for (long s : script.initial) a.load(s, script.initialTicks.get(s), script.initialThings.get(s));
        for (int t = 1; t <= ticks; t++) {
            a.tick(t, ref);
            apply(script, t, a, null);
        }
        // 2. Regions from tick 0.
        Map<Long, Long> early = new HashMap<>();
        Regions b = new Regions(0);
        for (long s : script.initial) b.load(s, script.initialTicks.get(s), script.initialThings.get(s));
        for (int t = 1; t <= ticks; t++) {
            b.tick(t, early);
            apply(script, t, null, b);
        }
        // 3. The original for K ticks, then the late install, then regions.
        Map<Long, Long> late = new HashMap<>();
        Serial c = new Serial();
        for (long s : script.initial) c.load(s, script.initialTicks.get(s), script.initialThings.get(s));
        for (int t = 1; t <= k; t++) {
            c.tick(t, late);
            apply(script, t, c, null);
        }
        Regions d = new Regions(k);
        int things = 0, scheduled = 0;
        Map<Long, Long> triggers = new HashMap<>();
        for (Map.Entry<Long, List<T>> e : c.ticks.entrySet()) {
            for (T t : e.getValue()) triggers.put(t.id, t.trigger);
            d.voidTicks.put(e.getKey(), new ArrayList<>(e.getValue()));
            scheduled += e.getValue().size();
        }
        for (Map.Entry<Long, List<Long>> e : c.things.entrySet()) {
            d.voidThings.put(e.getKey(), new ArrayList<>(e.getValue()));
            things += e.getValue().size();
        }
        d.disk.putAll(c.disk);
        d.diskThings.putAll(c.diskThings);
        // The land replay: every loaded section, in the order the chunk map gives (here: section order).
        for (long s : c.ticks.keySet()) d.load(s, null, null);
        check(d.voidTicks.isEmpty() && d.voidThings.isEmpty(), name + ": VOID holds nothing after the land replay");
        Map<Object, Integer> seenThings = new HashMap<>();
        Map<Long, Integer> seenTicks = new HashMap<>();
        boolean sameTrigger = true;
        for (Region r : d.land.regions()) {
            check(r.clock.tickTime() == k, name + ": a region starts on the game time");
            for (Part p : r.parts.values()) {
                for (Object o : p.things) seenThings.merge(o, 1, Integer::sum);
                for (Part.Tick t : p.ticks) {
                    seenTicks.merge(t.id, 1, Integer::sum);
                    Long was = triggers.get(t.id);
                    if (was == null || was != t.trigger() + 0L) sameTrigger = false;
                }
            }
        }
        check(seenThings.size() == things && seenThings.values().stream().allMatch(n -> n == 1), name + ": every thing in exactly one holder after the install");
        check(seenTicks.size() == scheduled && seenTicks.values().stream().allMatch(n -> n == 1), name + ": every scheduled tick in exactly one holder after the install");
        check(sameTrigger, name + ": no trigger moved at the install");
        check(d.land.regions().size() > 1, name + ": several regions");
        for (int t = k + 1; t <= ticks; t++) {
            d.tick(t, late);
            apply(script, t, null, d);
        }
        check(a.doubles == 0 && b.doubles == 0 && c.doubles == 0 && d.doubles == 0, name + ": no tick fired twice");
        check(ref.equals(early), name + ": regions from tick 0 fire every tick when the original does (" + ref.size() + " / " + early.size() + ")");
        check(ref.equals(late), name + ": the late start fires every tick when the original does (" + ref.size() + " / " + late.size() + ")");
        check(ref.size() > 100, name + ": enough ticks fired (" + ref.size() + ")");
    }

    private static void apply(Script script, int t, Serial s, Regions r) {
        long[] e = script.events.get(t);
        if (e == null) return;
        long sec = e[1];
        if (e[0] == 0) {
            if (s != null) s.unload(sec);
            else r.land.remove(sec);
        } else if (e[0] == 1) {
            if (s != null) s.load(sec, null, null);
            else r.load(sec, null, null);
        } else {
            List<T> fresh = List.of(new T(mix(sec) | 1L, 3), new T(mix(sec + 1) & ~1L, 7));
            List<Long> th = List.of(-sec);
            if (s != null) s.load(sec, fresh, th);
            else r.load(sec, fresh, th);
        }
    }

    /**
     * Global.wrap: the executor of a chunk body decides when the body runs. A body queued before the server's loop exists (no Global, no
     * region threads) runs, once they run, as a step of its section through the gate, and touches its region only while it holds it.
     */
    static void lazyStep() throws Exception {
        AtomicReference<Sim> current = new AtomicReference<>();
        List<Runnable> chunkExecutor = new ArrayList<>();
        AtomicInteger asStep = new AtomicInteger(), plain = new AtomicInteger();
        Random rnd = new Random(7);
        long section = Land.key(3, 3);
        // Queued before anything exists (protoChunkToFullChunk of a chunk loading at the late start, for example).
        for (int i = 0; i < 20; i++) {
            chunkExecutor.add(() -> {
                Sim g = current.get();
                if (g == null) {
                    plain.incrementAndGet();
                    return;
                }
                Gate.Step step = new Gate.Step(section, () -> g.land.owner(section), null, () -> {
                    g.touch(g.gate.server, g.land.owner(section), rnd);
                    asStep.incrementAndGet();
                });
                g.steps.runOrQueue(step, null);
            });
        }
        Sim sim = new Sim(11, 1_000_000);
        for (int x = 0; x < 6; x++) for (int z = 0; z < 6; z++) sim.land.add(Land.key(x, z));
        sim.setRegions(sim.land.regions());
        sim.start(4, (c, r, random) -> {
            sim.gate.beginUnit(c);
            try {
                sim.touch(c, r, random);
            } finally {
                sim.gate.endUnit(c);
                sim.units.incrementAndGet();
            }
        });
        current.set(sim);
        long end = System.nanoTime() + 2_000_000_000L;
        while (sim.ticks.get() < 200 && System.nanoTime() < end) sim.serve();
        for (Runnable r : chunkExecutor) r.run();
        end = System.nanoTime() + 10_000_000_000L;
        while (asStep.get() < 20 && System.nanoTime() < end) {
            sim.serve();
            sim.window();
        }
        long violationsBefore = sim.violations.get(), overlapsBefore = sim.overlaps.get();
        // The control: the same body run plainly on the Server thread while the region ticks is counted.
        sim.touch(sim.gate.server, sim.land.owner(section), rnd);
        long counted = sim.violations.get() - violationsBefore;
        sim.stop();
        System.out.printf("late step: %d bodies as steps, %d plain, violations %d (control %d), overlaps %d; %s%n", asStep.get(), plain.get(), violationsBefore, counted,
            sim.overlaps.get(), sim.counters());
        check(asStep.get() == 20 && plain.get() == 0, "late step: every body queued before the loop ran as a step after it started");
        check(violationsBefore == 0 && overlapsBefore == 0, "late step: no touch outside the owner (" + sim.firstViolation + ", " + sim.firstOverlap + ")");
        check(counted == 1, "late step: the violation counter sees a plain run");
    }
}
