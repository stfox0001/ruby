package rustcore.region;

import net.minecraft.util.profiling.Profiler;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityTickList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rustcore.Crowd;
import rustcore.cells.CellMap;
import rustcore.cells.Cells;
import rustcore.cells.Switch;
import rustcore.mixin.region.ChunkCacheAccess;
import rustcore.mixin.region.LevelAccess;
import rustcore.mixin.region.TickListAccess;

/**
 * Runs the entity loop of ServerLevel.tick: players first, then all regions at the same time, then what is left over. Everything
 * else of the tick stays on the server thread and as it was.
 */
public final class Phase {
    public enum Mode {
        /** The original loop, only timed. */
        OFF,
        /** The original loop and order. Counts and times what regions would do. */
        SHADOW,
        /** The order and the random numbers of regions, but all on the server thread. */
        SPLIT,
        PARALLEL
    }

    static final Logger LOG = LoggerFactory.getLogger("ruby");
    private static final Set<String> KNOWN = Set.of("minecraft", "forge", "ruby", "hordelab");
    /** Written after an error that looks like a race: the world may be damaged, so a person has to look before the next try. */
    private static final Path STOPPED = Path.of("config", "rustcore-regions-off.txt");
    /** One worker for each region, but two cores stay free for the system and the garbage collector. */
    private static final int WORKERS = Math.max(1, Integer.getInteger(rustcore.RubyProperties.key("ruby.regionWorkers"), Runtime.getRuntime().availableProcessors() / 2 - 2));

    /** True only while regions run (with free regions: while any wave of cells runs). Not volatile: workers start and end with a lock, and the hooks read it very often. */
    public static boolean active;
    /** True only while a wave of cells runs (rustcore.cells). Some hooks then let reads through that only change while all cells stand still. */
    public static boolean cellWave;
    /** Changes when chunks were loaded or unloaded within the phase, which happens only while all stand still. */
    static int chunkChanges;
    static int number;
    static Thread server;
    /** In shadow and split: the region whose entity the server thread is ticking. */
    private static Region serial;

    private static Mode mode = Mode.OFF, wanted;
    private static Gate gate = new Gate();
    private static final List<RegionThread> THREADS = new ArrayList<>();
    private static ServerLevel[] levels = {};
    private static final Map<ServerLevel, History> HISTORY = new IdentityHashMap<>();
    private static Stats stats = new Stats();
    private static long lastReport;
    private static boolean checked, stuck;

    private Phase() {}

    // What the hooks ask.

    /** The region this thread ticks right now, or null. */
    public static Region region() {
        if (!active) return null;
        Thread thread = Thread.currentThread();
        if (thread instanceof RegionThread worker) return worker.region;
        // A pool thread of the free regions while it runs a cell (FreeCells).
        if (thread instanceof FreeCells.Worker cells) return cells.cell();
        return thread == server ? serial : null;
    }

    /** Stops the others for one call. The caller has to make the call itself and then leave. Null: nothing to do, go on. */
    public static Region stop(Why why) {
        Region r = region();
        if (r == null || r.exclusive()) return null;
        if (r.observed()) {
            r.count(why, r.id);
            return null;
        }
        r.enter(why, r.id);
        return r;
    }

    /** Stops the others until the entity has been ticked. For what is rare, or goes on after the call. */
    public static void hold(Why why) {
        Region r = region();
        if (r != null && !r.exclusive()) r.hold(why, r.id);
    }

    /** The same for what has no known reach. */
    public static void holdAll(Why why) {
        Region r = region();
        if (r != null) r.hold(why, Gate.ANY);
    }

    /** Before an entity is changed: stops the others when it is not of this region. */
    public static void change(Why why, Entity entity) {
        Region r = region();
        if (r == null || entity == r.current || entity == null) return;
        if (r.cells() && entity instanceof ServerPlayer) {
            if (!r.exclusive()) r.holdPlayer(why);
            return;
        }
        int owner = r.owner(entity);
        if (owner != r.id) r.hold(why, owner);
    }

    public static void move(Entity entity, double x, double z) {
        Region r = region();
        if (r == null || !rustcore.Platform.get().isAddedToWorld(entity)) return;
        int owner = r.owner(entity);
        if (owner == r.id) owner = r.owner(x, z);
        if (owner != r.id) r.hold(Why.MOVE, owner);
    }

    /** True on every worker. They run inside the tick of the server, where a task for the server thread is done at once. */
    public static boolean worker() {
        return active && Thread.currentThread() instanceof RegionThread;
    }

    public static void chunksChanged() {
        if (active) chunkChanges++;
    }

    /** Makes a thread the server thread for all who ask a level or its chunks. Only while nobody else runs. */
    static void lend(Thread thread) {
        for (ServerLevel level : levels) {
            ((LevelAccess) level).rustcore$thread(thread);
            ((ChunkCacheAccess) level.getChunkSource()).rustcore$mainThread(thread);
        }
    }

    // The phase.

    /** Replaces entityTickList.forEach in ServerLevel.tick. */
    public static void run(ServerLevel level, EntityTickList list, Consumer<Entity> tick) {
        long begin = System.nanoTime();
        stats.entities += ((TickListAccess) list).rustcore$active().size();
        if (Switch.ON && (mode == Mode.SPLIT || mode == Mode.PARALLEL) && !watched(level)) {
            try {
                cells(level, list, tick, begin);
            } finally {
                active = false;
                cellWave = false;
                serial = null;
            }
            stats.phase += System.nanoTime() - begin;
            return;
        }
        Regions regions = mode == Mode.OFF || watched(level) ? null : Regions.of(level, HISTORY.computeIfAbsent(level, l -> new History()));
        if (regions == null) {
            // Ordered parallel (off by default, constants): the window of the level's loop, and the lockstep hash after it.
            if (rustcore.ordered.OrderedFlag.ON || rustcore.ordered.WorldHash.ON) rustcore.ordered.Ordered.walk(level, list::forEach, tick);
            else list.forEach(tick);
        } else {
            number++;
            regions.number = number;
            chunkChanges++;
            try {
                divided(level, list, tick, regions, begin);
            } finally {
                active = false;
                serial = null;
            }
        }
        stats.phase += System.nanoTime() - begin;
    }

    /** The profiler and Forge's timings follow one entity at a time. */
    private static boolean watched(ServerLevel level) {
        return Profiler.get() != InactiveProfiler.INSTANCE || rustcore.Platform.get().entityTimingsOn();
    }

    private static void divided(ServerLevel level, EntityTickList list, Consumer<Entity> tick, Regions regions, long begin) {
        History history = HISTORY.get(level);
        // New entities do not tick in the tick they appear in, and removed ones are skipped by the original code, so a copy means the same.
        List<Entity> all = new ArrayList<>();
        list.forEach(all::add);
        regions.regions = new Region[regions.count];
        // Seeds are drawn here, one after another, so they do not depend on timing.
        for (int i = 0; i < regions.count; i++) regions.regions[i] = new Region(i, regions, gate, mode == Mode.SHADOW ? null : level.random.nextLong());
        regions.divide(all, number);
        long t = System.nanoTime();
        stats.divide += t - begin;
        long left = mode == Mode.SHADOW ? shadow(list, tick, regions, history) : apart(level, tick, regions, history, t);

        long sum = 0, longest = 0;
        history.cost.clear();
        for (Region r : regions.regions) {
            sum += r.nanos;
            longest = Math.max(longest, r.nanos);
            history.cost.put(regions.leader(r.id), r.nanos);
            for (int i = 0; i < r.stops.length; i++) {
                stats.stops[i] += r.stops[i];
                stats.stopped += r.stops[i];
                if (Why.ALL[i].foreign()) stats.foreign += r.stops[i];
            }
            for (int i = 0; i < r.conflicts.length; i++) if (i != r.id && r.conflicts[i] > 0) history.conflict(regions.pairOf(r.id, i), r.conflicts[i]);
            stats.waited += r.waited;
            stats.slept += r.slept;
            stats.inRegions += r.ticked;
        }
        stats.divided++;
        stats.regions += regions.count;
        stats.sum += sum;
        stats.longest += longest;
        for (int i = 0; i < stats.serialBy.length; i++) stats.serialBy[i] += regions.reasons[i];
        stats.joined += history.end(sum + left, level.getGameTime());
    }

    /**
     * rustcore.cells: the whole level is one region, and its entity phase is cut into cells. Players first, then up to Cells.WAVES waves:
     * each wave cuts the entities that are left into rectangles of chunks and ticks those at least Cells.BAND blocks away from every cut
     * at the same time, on the gate and the hooks of the prototype, with a barrier at the end. Entities in a band wait for the next wave,
     * whose cuts lie elsewhere. What is left after the last wave, and every entity with a reason of its own, is ticked here, in order.
     */
    private static void cells(ServerLevel level, EntityTickList list, Consumer<Entity> tick, long begin) {
        List<Entity> all = new ArrayList<>();
        list.forEach(all::add);
        List<Entity> wave = new ArrayList<>(all.size()), left = new ArrayList<>();
        // Pinning, with cells off inside pinned areas: their entities never go into a wave; they tick serially after
        // the waves (in the list's order, before those left in the bands), as the bands do. Without pinned sections nothing changes here.
        it.unimi.dsi.fastutil.longs.LongOpenHashSet pinned = null;
        if (rustcore.Pinned.cellsOff()) {
            net.minecraft.server.level.DistanceManager dm = ((rustcore.mixin.cells.PinChunksAccess) level.getChunkSource()).rustcore$pinDistanceManager();
            pinned = rustcore.Pinned.sections(level, ((rustcore.mixin.TicketAccess) ((rustcore.mixin.cells.PinTicketsAccess) dm).rustcore$pinStorage()).rustcore$pinTickets());
            if (pinned.isEmpty()) pinned = null;
        }
        int pinnedCount = 0;
        for (Entity e : all) {
            if (e instanceof ServerPlayer) continue;
            if (pinned != null) {
                // M9: a mod's getRootVehicle may throw; such an entity is ticked serially, as a pinned one.
                Entity root;
                try {
                    root = e.getRootVehicle();
                } catch (Throwable t) {
                    root = null;
                }
                if (root == null || pinned.contains(rustcore.free.Land.key(root.getBlockX() >> 6, root.getBlockZ() >> 6))) {
                    left.add(e);
                    pinnedCount++;
                    continue;
                }
            }
            wave.add(e);
        }
        int maxCells = Math.min(Cells.MAX, Math.max(2, WORKERS));
        // When no wave can run (CellMap.build refuses FEW for exactly this), everything is ticked below in the list's own order, as
        // without cells: players first only when cells really run.
        boolean inOrder = Cells.WAVES < 1 || wave.size() < 2 * Cells.MIN || maxCells < 2;
        if (!inOrder) for (Entity e : all) if (e instanceof ServerPlayer) tick.accept(e);
        long afterPlayers = System.nanoTime();
        stats.players += afterPlayers - begin;
        boolean counted = !level.players().isEmpty();
        if (counted) Cells.tick(all.size());
        int[] reasons = new int[Regions.Serial.values().length];
        reasons[Regions.Serial.PINNED.ordinal()] += pinnedCount;
        // One choice of prices and gain for all waves of this tick, made by rustcore.cells.Plan on earlier ticks.
        rustcore.cells.Plan.Choice choice = rustcore.cells.Plan.choice();
        for (int w = 0; w < Cells.WAVES && !wave.isEmpty(); w++) {
            long t0 = System.nanoTime();
            int n = wave.size();
            double[] xs = new double[n], zs = new double[n], ws = new double[n];
            double known = 0;
            int measured = 0;
            for (int i = 0; i < n; i++) {
                Entity e = wave.get(i), root;
                try {
                    root = e.getRootVehicle();
                } catch (Throwable thrown) {
                    // A mod override: divideCells sends this one to the original consumer and its guard.
                    root = e;
                }
                xs[i] = root.getX();
                zs[i] = root.getZ();
                ws[i] = ((Owned) e).rustcore$cost();
                if (ws[i] > 0) {
                    known += ws[i];
                    measured++;
                }
            }
            // An entity not measured yet (new, or never ticked in cells) counts as the average one.
            double usual = measured > 0 ? known / measured : 1;
            for (int i = 0; i < n; i++) if (!(ws[i] > 0)) ws[i] = usual;
            if (counted && w == 0 && Cells.sampleDensest(level.getGameTime())) Cells.densest(CellMap.densest(xs, zs, ws, n), CellMap.chunks(xs, zs, n));
            if (w == 0) {
                Cells.maybeDump(level.getGameTime(), xs, zs, ws, n);
                if (counted) rustcore.cells.Plan.offer(level.getGameTime(), xs, zs, ws, n, maxCells, Cells.BAND, Cells.MIN, Cells.MIN_LATE, Cells.WAVES);
            }
            CellMap.Refused[] why = new CellMap.Refused[1];
            CellMap map = CellMap.build(xs, zs, ws, n, maxCells, Cells.BAND, w == 0 ? Cells.MIN : Cells.MIN_LATE, choice.price(w), choice.gain(w), why);
            if (map == null) {
                if (counted && w == 0) Cells.refused(why[0]);
                break;
            }
            if (counted && w == 0) Cells.firstWave(map);
            number++;
            chunkChanges++;
            Regions regions = Regions.cells(level, map);
            regions.regions = new Region[map.count];
            for (int i = 0; i < map.count; i++) regions.regions[i] = new Region(i, regions, gate, level.random.nextLong());
            List<Entity> next = new ArrayList<>();
            regions.divideCells(wave, number, Cells.BAND, next, left);
            int[] given = new int[map.count];
            for (int i = 0; i < map.count; i++) given[i] = regions.regions[i].work.size();
            long t1 = System.nanoTime();
            stats.divide += t1 - t0;
            rustcore.cells.Presence.take(level);
            cellWave = true;
            active = true;
            if (mode == Mode.PARALLEL) {
                Region[] order = regions.regions.clone();
                // Heaviest cell first, by the measured work, so that it does not start last.
                Arrays.sort(order, (a, b) -> Double.compare(map.work(b.id), map.work(a.id)));
                together(regions.regions, order, tick, 0);
            } else {
                for (Region r : regions.regions) {
                    serial = r;
                    long start = System.nanoTime();
                    for (Entity entity : r.work) r.tickOne(entity, tick);
                    r.nanos = System.nanoTime() - start;
                }
                serial = null;
            }
            active = false;
            cellWave = false;
            rustcore.cells.Presence.end();
            long t2 = System.nanoTime();
            stats.regionPart += t2 - t1;
            long stopBefore = stats.stop;
            if (mode == Mode.PARALLEL) merge(level, regions, t2);
            long sum = 0, longest = 0;
            Set<Thread> threads = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            for (Region r : regions.regions) {
                sum += r.nanos;
                longest = Math.max(longest, r.nanos);
                if (r.thread != null && !r.work.isEmpty()) threads.add(r.thread);
                for (int i = 0; i < r.stops.length; i++) {
                    stats.stops[i] += r.stops[i];
                    stats.stopped += r.stops[i];
                    if (Why.ALL[i].foreign()) stats.foreign += r.stops[i];
                }
                stats.waited += r.waited;
                stats.slept += r.slept;
                stats.inRegions += r.ticked;
            }
            for (int i = 0; i < reasons.length; i++) reasons[i] += regions.reasons[i];
            stats.divided++;
            stats.regions += map.count;
            stats.sum += sum;
            stats.longest += longest;
            long waited = 0;
            for (Region r : regions.regions) waited += r.waited;
            if (counted) Cells.wave(map, given, t1 - t0, t2 - t1, sum, longest, mode == Mode.PARALLEL ? threads.size() : 1, stats.stop - stopBefore, waited);
            wave = next;
        }
        // In the band after the last wave, or no cut found.
        reasons[Regions.Serial.STRIP.ordinal()] += wave.size();
        left.addAll(wave);
        long t = System.nanoTime();
        // Measured too, so that the next cut knows their work when they leave the band.
        long before = t;
        List<Entity> rest = inOrder ? all : left;
        // Ordered parallel (off by default): one window over the serial remainder, the dense heart of the horde.
        if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.loopStart(rustcore.ordered.Ordered.cellsKey(level), rest);
        try {
        for (Entity e : rest) {
            if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.before(e);
            tick.accept(e);
            long after = System.nanoTime();
            if (e instanceof ServerPlayer) {
                before = after;
                continue;
            }
            Cells.measured((Owned) e, after - before);
            before = after;
        }
        } finally {
            if (rustcore.ordered.OrderedFlag.ON) rustcore.ordered.Ordered.loopEnd(rustcore.ordered.Ordered.cellsKey(level));
        }
        long end = System.nanoTime();
        stats.serial += end - t;
        for (int i = 0; i < stats.serialBy.length; i++) stats.serialBy[i] += reasons[i];
        if (counted) {
            Regions.Serial[] names = Regions.Serial.values();
            String[] text = new String[names.length];
            for (int i = 0; i < names.length; i++) text[i] = names[i].name().toLowerCase(Locale.ROOT);
            Cells.end(end - begin, afterPlayers - begin, end - t, text, reasons);
        }
    }

    /** Returns the time of what regions would leave over. */
    private static long shadow(EntityTickList list, Consumer<Entity> tick, Regions regions, History history) {
        // Left over, players, number of left over entities so far.
        long[] left = new long[3];
        active = true;
        list.forEach(entity -> {
            Owned owned = (Owned) entity;
            Region r = owned.rustcore$serial() ? null : regions.regions[owned.rustcore$region()];
            serial = r;
            long t = System.nanoTime();
            if (r != null) r.tickOne(entity, tick);
            else tick.accept(entity);
            t = System.nanoTime() - t;
            serial = null;
            if (r != null) {
                r.nanos += t;
            } else if (entity instanceof ServerPlayer) {
                left[1] += t;
            } else {
                left[0] += t;
                long border = regions.borders.getLong((int) left[2]++);
                if (border >= 0) history.strip(border, t);
            }
        });
        active = false;
        stats.serial += left[0];
        stats.players += left[1];
        return left[0];
    }

    /** Split and parallel. Returns the time of the left over entities. */
    private static long apart(ServerLevel level, Consumer<Entity> tick, Regions regions, History history, long begin) {
        for (Entity player : regions.players) tick.accept(player);
        long t = System.nanoTime();
        stats.players += t - begin;

        active = true;
        if (mode == Mode.PARALLEL) {
            Region[] order = regions.regions.clone();
            Arrays.sort(order, (a, b) -> Long.compare(history.cost.get(regions.leader(b.id)), history.cost.get(regions.leader(a.id))));
            together(regions.regions, order, tick, 0);
        } else {
            for (Region r : regions.regions) {
                serial = r;
                long start = System.nanoTime();
                for (Entity entity : r.work) r.tickOne(entity, tick);
                r.nanos = System.nanoTime() - start;
            }
            serial = null;
        }
        active = false;
        long end = System.nanoTime();
        stats.regionPart += end - t;
        if (mode == Mode.PARALLEL) merge(level, regions, end);
        t = System.nanoTime();
        stats.merge += t - end;

        for (int i = 0; i < regions.serial.size(); i++) {
            long border = regions.borders.getLong(i), start = border < 0 ? 0 : System.nanoTime();
            tick.accept(regions.serial.get(i));
            if (border >= 0) history.strip(border, System.nanoTime() - start);
        }
        long left = System.nanoTime() - t;
        stats.serial += left;
        return left;
    }

    private static void merge(ServerLevel level, Regions regions, long end) {
        if (gate.firstIdle != 0) stats.idle += Math.max(0, end - gate.firstIdle);
        stats.stop += gate.stopNanos;
        stats.nested += gate.nested;
        for (RegionThread thread : THREADS) Crowd.add(thread.crowd);
        Throwable error = gate.error();
        if (error != null) failed(error);
        var tickets = level.getChunkSource();
        for (Region r : regions.regions) {
            for (Long2IntMap.Entry e : r.tickets.long2IntEntrySet()) {
                ChunkPos pos = new ChunkPos(e.getLongKey());
                tickets.addTicket(new Ticket(TicketType.UNKNOWN, e.getIntValue()), pos);
            }
            stats.tickets += r.tickets.size();
        }
    }

    /** False when the time was over before the regions were done. */
    private static boolean together(Region[] regions, Region[] order, Consumer<Entity> tick, long giveUp) {
        while (THREADS.size() < Math.min(WORKERS, order.length)) {
            RegionThread thread = new RegionThread(gate, THREADS.size() + 1);
            THREADS.add(thread);
            thread.start();
        }
        gate.start(regions, order, tick);
        return gate.finish(giveUp);
    }

    /** Ends the tick as the original would, with the same exception. */
    private static void failed(Throwable error) {
        if (looksLikeRace(error)) {
            StringWriter text = new StringWriter();
            text.append("Regions met an error that may come from two threads at once. The world may be damaged, so parallel stays off.\nDelete this file to allow it again.\n\n");
            error.printStackTrace(new PrintWriter(text, true));
            try {
                Files.createDirectories(STOPPED.getParent());
                Files.writeString(STOPPED, text.toString());
            } catch (IOException e) {
                LOG.error("[ruby] cannot write {}", STOPPED, e);
            }
            LOG.error("[ruby] possible race between regions. Parallel stays off until {} is deleted", STOPPED);
        }
        Phase.<RuntimeException>rethrow(error);
    }

    private static boolean looksLikeRace(Throwable error) {
        int depth = 0;
        for (Throwable e = error; e != null && depth < 20; e = e.getCause(), depth++) {
            if (e instanceof ConcurrentModificationException || String.valueOf(e.getMessage()).contains("multiple threads")) return true;
            StackTraceElement[] stack = e.getStackTrace();
            boolean broken = e instanceof IndexOutOfBoundsException || e instanceof NullPointerException || e instanceof ClassCastException;
            // A collection that breaks inside itself.
            if (broken && stack.length > 0 && (stack[0].getClassName().startsWith("java.util.") || stack[0].getClassName().startsWith("it.unimi.dsi.fastutil."))) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void rethrow(Throwable error) throws T {
        throw (T) error;
    }

    // Switching and reports.

    public static void start() {
        if (!Hooks.INSTALLED) {
            if (Hooks.ASKED.equals("free")) {
                if ("turn".equals(rustcore.free.Free.MODE)) LOG.info("[ruby] regions=free: independent region clocks, mode turn (part 1c: regions tick one after another on the Server thread)");
                else if ("window".equals(rustcore.free.Free.MODE)) LOG.info("[ruby] regions=free: independent region clocks, mode window (part 1d: window loop, region ticks in turn on the Server thread)");
                else if ("free".equals(rustcore.free.Free.MODE)) LOG.info("[ruby] regions=free: independent region clocks, mode free (part 1e: region ticks on region threads)");
                else LOG.warn("[ruby] regions=free: mode {} does not exist, use free, window or turn; the levels run without regions", rustcore.free.Free.MODE);
            }
            else if (!Hooks.ASKED.equals("off")) LOG.warn("[ruby] regions: unknown value {}, use off, on, shadow, split or parallel", Hooks.ASKED);
            return;
        }
        server = Thread.currentThread();
        stuck = false;
        gate = new Gate();
        stats = new Stats();
        lastReport = System.nanoTime();
        wanted = Hooks.ASKED.equals("on") ? null : Mode.valueOf(Hooks.ASKED.toUpperCase(Locale.ROOT));
        LOG.info("[ruby] regions: hooks asked for, mode OFF, next {}", wanted);
    }

    public static void stop() {
        if (!Hooks.INSTALLED) return;
        report(true);
        use(Mode.OFF);
        gate.close();
        THREADS.clear();
        levels = new ServerLevel[0];
        server = null;
    }

    /** The switch happens at the end of the server tick. */
    public static int ask(Mode next, CommandSourceStack source) {
        if (!Hooks.INSTALLED) {
            String text = "[ruby] regions stay OFF: this server was started without -Druby.regions=on, so the hooks are not there";
            LOG.warn(text);
            source.sendFailure(Component.literal(text));
            return 0;
        }
        wanted = next;
        source.sendSuccess(() -> Component.literal("[ruby] regions switch to " + next + " at the end of this tick, see the log"), false);
        return 1;
    }

    /** At the end of every server tick. */
    public static void tick(MinecraftServer running) {
        if (!Hooks.INSTALLED) return;
        stats.ticks++;
        if (wanted != null) {
            Mode next = wanted;
            wanted = null;
            report(true);
            String problem = next == Mode.OFF ? null : problem(next, running);
            if (problem != null) {
                LOG.warn("[ruby] regions {} refused, they are OFF: {}", next, problem);
                next = Mode.OFF;
            }
            use(next);
            LOG.info("[ruby] regions mode {}, up to {} workers. Workers use the original path search, so compare with path off", mode, WORKERS);
        }
        report(false);
    }

    private static void use(Mode next) {
        mode = next;
        stats = new Stats();
        lastReport = System.nanoTime();
        HISTORY.clear();
        randoms(next == Mode.SPLIT || next == Mode.PARALLEL);
    }

    /** Done late, so that it stands in front of what other mods put there. */
    private static void randoms(boolean ours) {
        for (ServerLevel level : levels) {
            if (ours && !(level.random instanceof RegionRandom)) ((LevelAccess) level).rustcore$random(new RegionRandom(level.random));
            else if (!ours && level.random instanceof RegionRandom random) ((LevelAccess) level).rustcore$random(random.before);
        }
    }

    private static String problem(Mode next, MinecraftServer running) {
        if (stuck) return "a worker hung in the test, restart the server first";
        if (!checked) {
            List<String> missing = Hooks.missing();
            missing.forEach(m -> LOG.warn("[ruby] region hook missing: {}", m));
            if (!missing.isEmpty()) return missing.size() + " hook classes are not complete, see above";
            LOG.info("[ruby] regions: all {} hook classes are in place", Hooks.count());
            checked = true;
        }
        List<ServerLevel> found = new ArrayList<>();
        running.getAllLevels().forEach(found::add);
        levels = found.toArray(new ServerLevel[0]);
        if (next != Mode.PARALLEL) return null;
        Set<String> others = new TreeSet<>();
        others.addAll(rustcore.Platform.get().modIds());
        others.removeAll(KNOWN);
        others.removeAll(rustcore.Platform.get().builtinModIds());
        // With -Druby.scan=on the scan decides about other mods; without it parallel needs a server without them.
        if (!others.isEmpty()) return "parallel is only for a server without other mods, and there are " + others.size() + ": " + others;
        if (Files.exists(STOPPED)) return STOPPED + " exists after an earlier error. Read it, check the world, then delete it";
        if (rustcore.Platform.get().removesErroringEntities()) return "removeErroringEntities would hide errors of the workers";
        String unknown = RegionCheck.loadEntityClasses();
        return unknown != null ? unknown : RegionCheck.test(running.overworld());
    }

    /** Runs one piece of work on a worker which owns the whole level. Returns what is wrong, or null. */
    static String onWorker(ServerLevel level, Runnable work) {
        randoms(true);
        number++;
        chunkChanges++;
        Regions whole = Regions.whole(level);
        whole.regions = new Region[] {new Region(0, whole, gate, 0L)};
        whole.regions[0].work.add(null);
        active = true;
        try {
            if (!together(whole.regions, whole.regions, e -> work.run(), 5_000_000_000L)) {
                // It waits for the server thread, which goes on now. This gate and its thread must not be used again.
                stuck = true;
                gate.abandon();
                return "the test on a worker did not end within 5 s";
            }
            Throwable error = gate.error();
            if (error != null) LOG.error("[ruby] the test on a worker failed", error);
            return error == null ? null : "the test on a worker failed: " + error;
        } finally {
            active = false;
        }
    }

    /** Also compares all lists of entities. */
    public static int status(CommandSourceStack source) {
        List<String> lines = new ArrayList<>();
        // The default free regions (rustcore.free) are not this barrier prototype: then say how they run instead of "OFF, not installed".
        if (!Hooks.INSTALLED && rustcore.free.Free.ON) lines.add(rustcore.free.Global.statusLine());
        else lines.add("[ruby] regions " + mode + (Hooks.INSTALLED ? "" : ", not installed: start with -Druby.regions=on"));
        if (Hooks.INSTALLED && (checked || Hooks.missing().isEmpty())) {
            lines.add(stats.text(mode));
            int problems = 0;
            for (ServerLevel level : source.getServer().getAllLevels()) {
                List<String> found = RegionCheck.audit(level);
                problems += found.size();
                found.stream().limit(20).forEach(p -> LOG.error("[ruby] region audit {}: {}", level.dimension().identifier(), p));
            }
            lines.add("[ruby] region audit: " + problems + " problems");
        }
        for (String line : lines) {
            LOG.info(line);
            source.sendSuccess(() -> Component.literal(line), false);
        }
        return 1;
    }

    private static void report(boolean force) {
        long now = System.nanoTime();
        if (stats.ticks == 0 || !force && now - lastReport < 10_000_000_000L) return;
        lastReport = now;
        LOG.info(stats.text(mode));
        if (Switch.ON) Cells.report(stats.ticks);
        stats = new Stats();
    }
}
