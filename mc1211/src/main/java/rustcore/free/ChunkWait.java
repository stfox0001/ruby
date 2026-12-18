package rustcore.free;

import com.mojang.logging.LogUtils;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import net.minecraft.world.phys.AABB;
import rustcore.mixin.free.ChunkMapAccess;

/** Lets unrelated regions run while a movement chunk future is incomplete. */
public final class ChunkWait {
    public static final boolean ON = Global.THREADS && !"off".equalsIgnoreCase(
        System.getProperty(rustcore.RubyProperties.key("ruby.free.chunkWaitRelease"), "on").trim());
    private static final long GRACE = 2_000_000L, RETRY = 3_000_000L;
    private static final double BORDER = 30_000_000.0;
    private static final int MARGIN = 16;
    private static final Logger LOG = LogUtils.getLogger();
    private static final Probe PROBE = ON ? Probe.read() : null;
    private static boolean probeUsed;
    private static TimedProbe activeProbe;

    // Server-thread-only; task scopes bound nested packet/lookup hooks.
    private static Move move;
    private static int tasks;
    private static boolean releasing;
    static final String[] MISS_NAMES = {"noMove", "window", "lookup", "release", "regions", "noTask", "otherThread", "calls"};
    static final long[] MISS = new long[MISS_NAMES.length];
    private static final LongAdder OTHER_THREAD = new LongAdder();
    private static long windowTasks, tickTasks, packetTasks, moves, moveNoTask, fullLookups, levelLookups;
    private static long moveWait, entryWait, fallbackWait, attempts, retries;
    private static long testServerChecks, testMoveChecks, probeMatched, probeBlocked, probeFired;

    enum Why {
        mode, windowClosed, landClosed, stoppedMidTick, notFullyParked, inStep, stopHeld, lockstep, cells,
        carpet, reload, isolate, previousParkFault, contextChanged,
        noPosition, passenger, dimensionChange, ineligibleLevel, invalidPosition, wideFootprint, offFootprint,
        pauseEntered, blockedBeforePrep, staleLastLive, noOtherLive, readyBeforePrep, prepStarted,
        readyAfterPrep, blockedAfterPrep, noOtherAfterPrep, gateReleased, gateReleaseFault,
        reparkWaiting, reparked, reparkTimeout, reparkFault
    }

    private static final Why[] WHYS = Why.values();
    private static final long[] DETAILS = new long[WHYS.length];

    static void count(Why why) {
        DETAILS[why.ordinal()]++;
    }

    static String misses() {
        StringBuilder b = new StringBuilder();
        long other = OTHER_THREAD.sumThenReset();
        for (int i = 0; i < MISS.length; i++) {
            long n = MISS[i];
            if (i == 6 || i == 7) n += other;
            b.append(' ').append(MISS_NAMES[i]).append('=').append(n);
            MISS[i] = 0;
        }
        b.append(" | task entry: windowTasks=").append(windowTasks).append(" tickTasks=").append(tickTasks)
            .append(" packetTasks=").append(packetTasks)
            .append(" moves=").append(moves).append(" moveNoTask=").append(moveNoTask)
            .append(" fullLookups=").append(fullLookups).append(" levelLookups=").append(levelLookups)

            .append(" moveWait=").append(moveWait).append(" fallbackWait=").append(fallbackWait)
            .append(" | wait attempts: entryWait=").append(entryWait).append(" attempts=").append(attempts)
            .append(" retries=").append(retries);
        for (Why why : WHYS) {
            b.append(' ').append(why.name()).append('=').append(DETAILS[why.ordinal()]);
            DETAILS[why.ordinal()] = 0;
        }

        b.append(" | movement probe: testServerChecks=").append(testServerChecks).append(" testMoveChecks=").append(testMoveChecks)
            .append(" probeMatched=").append(probeMatched).append(" probeBlocked=").append(probeBlocked)
            .append(" probeFired=").append(probeFired);
        windowTasks = tickTasks = packetTasks = moves = moveNoTask = fullLookups = levelLookups =
            moveWait = entryWait = fallbackWait = attempts = retries = 0;
        testServerChecks = testMoveChecks = probeMatched = probeBlocked = probeFired = 0;
        return b.toString();
    }

    static Move enterWindowTask() {
        if (!active()) return null;
        windowTasks++;
        return enterTask();
    }

    static void leaveWindowTask(Move previous) {
        if (active()) leaveTask(previous);
    }

    public static boolean active() {
        return ON && !Lockstep.on();
    }

    private static Move enterTask() {
        Move previous = move;
        move = null;
        tasks++;
        return previous;
    }

    private static void leaveTask(Move previous) {
        move = previous;
        tasks--;
    }

    /** Wraps direct TickTask.run on the Server thread to track task scope and verify park state. */
    public static void runTickTask(Runnable body) {
        runTask(body, false);
    }

    /** 1.21.9+ schedules packets independently of TickTask. Scope one packet, never the whole drain. */
    public static void runPacketTask(Runnable body) {
        runTask(body, true);
    }

    private static void runTask(Runnable body, boolean packet) {
        Global g = active() ? Global.current() : null;
        if (g == null || Thread.currentThread() != g.thread) {
            body.run();
            return;
        }
        g.checkChunkWaitPark();
        if (packet) packetTasks++;
        else tickTasks++;
        Move previous = enterTask();
        try {
            body.run();
        } finally {
            leaveTask(previous);
            g.checkChunkWaitPark();
        }
    }

    public static void beginMove(ServerPlayer player, ServerboundMovePlayerPacket packet) {
        if (!active()) return;
        Global g = Global.current();
        // The wait rechecks full-park eligibility before touching the gate.
        if (g == null || Thread.currentThread() != g.thread || releasing || !g.windowOpen) return;
        if (tasks == 0) { moveNoTask++; return; }
        moves++;
        move = new Move(player, packet, move);
    }

    public static void endMove(ServerPlayer player, ServerboundMovePlayerPacket packet) {
        if (!active()) return;
        Global g = Global.current();
        if (g != null && Thread.currentThread() == g.thread && !releasing
            && move != null && move.player == player && move.packet == packet) move = move.previous;
    }

    public static void beginLookup(ServerChunkCache cache, int x, int z, ChunkStatus status, boolean load) {
        if (!active()) return;
        Global g = Global.current();
        if (g == null || Thread.currentThread() != g.thread || move == null || releasing) return;
        if (load && status == ChunkStatus.FULL) fullLookups++;
        move.lookup = new Lookup(cache, x, z, status, load, move.lookup);
    }

    public static void endLookup(ServerChunkCache cache, int x, int z, ChunkStatus status, boolean load) {
        if (!active()) return;
        Global g = Global.current();
        if (g == null || Thread.currentThread() != g.thread || move == null || releasing) return;
        for (Lookup l = move.lookup; l != null; l = l.previous) {
            if (l.cache == cache && l.x == x && l.z == z && l.status == status && l.load == load) {
                move.lookup = l.previous;
                return;
            }
        }
    }

    /**
     * Level's actual source call, outside ServerChunkCache's mixin chain. In particular, a mod can take an
     * early path from getChunk to getChunkBlocking before our getChunk HEAD executes. Do not reroute the lookup.
     */
    public static boolean hasMove(ChunkSource source) {
        Global g = active() ? Global.current() : null;
        return g != null && Thread.currentThread() == g.thread && move != null && !releasing
            && source instanceof ServerChunkCache;
    }

    public static ChunkAccess levelLookup(ChunkSource source, int x, int z, ChunkStatus status, boolean load,
                                          Supplier<ChunkAccess> original) {
        Global g = Global.current();
        if (!hasMove(source) || !(source instanceof ServerChunkCache cache)) return original.get();
        Move m = move;
        Lookup previousLevel = m.levelLookup, previousCache = m.lookup;
        m.lookup = null;
        Lookup witness = new Lookup(cache, x, z, status, load, null);
        m.levelLookup = witness;
        if (load && status == ChunkStatus.FULL) levelLookups++;
        try {
            ChunkAccess result = original.get();
            if (PROBE != null && !probeUsed && result instanceof LevelChunk)
                maybeProbe(g, m, witness);
            return result;
        } finally {
            m.lookup = previousCache;
            m.levelLookup = previousLevel;
        }
    }

    private static Lookup lookup(Move m) {
        return m.lookup != null ? m.lookup : m.levelLookup;
    }

    private static boolean matches(Object loop, Move m, Lookup l) {
        return l != null && !l.used && l.load && l.status == ChunkStatus.FULL && m.player.level() == l.level()
            && loop == ((ChunkMapAccess) l.cache.chunkMap).rustcore$mainExecutor();
    }

    public static BooleanSupplier wrapWait(Object loop, BooleanSupplier done) {
        if (!active()) return done;
        Global g = Global.current();
        if (g == null || Thread.currentThread() != g.thread) { OTHER_THREAD.increment(); return done; }
        MISS[7]++;
        if (releasing) { MISS[6]++; return done; }
        if (move == null) { MISS[tasks > 0 ? 0 : 5]++; return done; }
        Move m = move;
        Lookup l = lookup(m);
        if (!matches(loop, m, l)) { MISS[2]++; return done; }
        return new Wait(g, m, l, done, false);
    }

    /** Observes managedBlock predicate checks without altering the predicate result. */
    public static boolean testWait(Object loop, BooleanSupplier done) {
        if (!active()) return done.getAsBoolean();
        Global g = Global.current();
        if (g == null || Thread.currentThread() != g.thread) return done.getAsBoolean();
        testServerChecks++;
        if (move != null) testMoveChecks++;
        // MainThreadExecutor wraps the input in its fatal-exception check before calling super.
        // The active probe therefore follows the executor and its live lookup, not lambda identity.
        TimedProbe probe = activeProbe;
        if (probe != null && !releasing && probe.loop == loop && probe.move == move && lookup(move) == probe.lookup)
            probe.redirectChecks++;
        if (done instanceof Wait wait) return wait.getAsBoolean();
        if (releasing || move == null) return done.getAsBoolean();
        Move m = move;
        Lookup l = lookup(m);
        if (!matches(loop, m, l)) return done.getAsBoolean();
        Wait wait = l.fallback;
        if (wait == null || wait.done != done)
            l.fallback = wait = new Wait(g, m, l, done, true);
        return wait.getAsBoolean();
    }

    private static void maybeProbe(Global g, Move m, Lookup l) {
        if (!PROBE.matches(m, l) || move != m || lookup(m) != l || releasing) return;
        probeMatched++;
        Why blocked = g.chunkWaitBlock();
        if (blocked != null) {
            probeBlocked++;
            count(blocked);
            return;
        }
        Release request = Release.of(m, l);
        if (request == null || !g.otherChunkWaitRegion(request.keep())) {
            probeBlocked++;
            if (request != null) count(Why.noOtherLive);
            return;
        }
        probeUsed = true;
        probeFired++;
        LOG.info("[free] M4 one-shot: warm FULL movement lookup in test chunk {},{} (750 ms diagnostic condition)", l.x, l.z);
        var loop = ((ChunkMapAccess) l.cache.chunkMap).rustcore$mainExecutor();
        TimedProbe ready = new TimedProbe(loop, m, l);
        activeProbe = ready;
        try {
            loop.managedBlock(ready);
        } finally {
            activeProbe = null;
            g.checkChunkWaitPark();
        }
        LOG.info("[free] M4 one-shot done: redirect_checks={} released={}", ready.redirectChecks, l.used);
    }

    private record Probe(UUID player, int x, int z) {
        static Probe read() {
            String raw = System.getProperty(rustcore.RubyProperties.key("ruby.free.chunkWaitProbe"), "").trim();
            if (raw.isEmpty()) return null;
            try {
                String[] fields = raw.split(",", -1);
                if (fields.length != 3) throw new IllegalArgumentException();
                UUID id = UUID.fromString(fields[0].trim());
                if (!id.toString().equalsIgnoreCase(fields[0].trim())) throw new IllegalArgumentException();
                int x = Integer.parseInt(fields[1].trim()), z = Integer.parseInt(fields[2].trim());
                if (Math.abs((long) x) > (long) BORDER / 16 || Math.abs((long) z) > (long) BORDER / 16)
                    throw new IllegalArgumentException();
                return new Probe(id, x, z);
            } catch (IllegalArgumentException e) {
                LOG.warn("[free] movement wait probe not armed: expected -Druby.free.chunkWaitProbe=<player-uuid>,<chunk-x>,<chunk-z>");
                return null;
            }
        }

        boolean matches(Move m, Lookup l) {
            return l.x == x && l.z == z && l.load && l.status == ChunkStatus.FULL
                && m.packet.hasPosition() && player.equals(m.player.getUUID()) && m.player.isCreative()
                && l.level() == m.player.level() && l.level().dimension().equals(Level.OVERWORLD);
        }
    }

    private static final class TimedProbe implements BooleanSupplier {
        private final long deadline = System.nanoTime() + 750_000_000L;
        private final Object loop;
        private final Move move;
        private final Lookup lookup;
        private int redirectChecks;

        TimedProbe(Object loop, Move move, Lookup lookup) {
            this.loop = loop;
            this.move = move;
            this.lookup = lookup;
        }

        @Override
        public boolean getAsBoolean() {
            return System.nanoTime() - deadline >= 0;
        }
    }

    private static final class Wait implements BooleanSupplier {
        private final Global g;
        private final Move m;
        private final Lookup l;
        private final BooleanSupplier done;
        private final boolean fallback;
        private long nextTry;
        private boolean observed, attempted;

        Wait(Global g, Move m, Lookup l, BooleanSupplier done, boolean fallback) {
            this.g = g;
            this.m = m;
            this.l = l;
            this.done = done;
            this.fallback = fallback;
            this.nextTry = System.nanoTime() + GRACE;
        }

        @Override
        public boolean getAsBoolean() {
            if (done.getAsBoolean()) return true;
            if (!observed) {
                observed = true;
                moveWait++;
                if (fallback) fallbackWait++;
                else entryWait++;
            }
            if (l.used || System.nanoTime() - nextTry < 0) return false;
            if (attempted) retries++;
            attempted = true;
            attempts++;
            try {
                if (releasing || move != m || lookup(m) != l) {
                    MISS[1]++;
                    count(Why.contextChanged);
                    return false;
                }
                Why blocked = g.chunkWaitBlock();
                if (blocked != null) {
                    MISS[1]++;
                    count(blocked);
                    return false;
                }
                Release request = Release.of(m, l);
                if (request == null) { MISS[3]++; return false; }
                releasing = true;
                try {
                    // Refusals are retryable; mark used only after release and full repark.
                    if (g.pauseChunkWait(done, request)) l.used = true;
                } finally {
                    releasing = false;
                }
                return done.getAsBoolean();
            } finally {
                nextTry = System.nanoTime() + RETRY;
            }
        }
    }

    static final class Move {
        final ServerPlayer player;
        final ServerboundMovePlayerPacket packet;
        final Move previous;
        final AABB start;
        Lookup lookup, levelLookup;

        Move(ServerPlayer player, ServerboundMovePlayerPacket packet, Move previous) {
            this.player = player;
            this.packet = packet;
            this.previous = previous;
            this.start = player.getBoundingBox();
        }
    }

    private static final class Lookup {
        final ServerChunkCache cache;
        final int x, z;
        final ChunkStatus status;
        final boolean load;
        final Lookup previous;
        boolean used;
        Wait fallback;

        Lookup(ServerChunkCache cache, int x, int z, ChunkStatus status, boolean load, Lookup previous) {
            this.cache = cache;
            this.x = x;
            this.z = z;
            this.status = status;
            this.load = load;
            this.previous = previous;
        }

        net.minecraft.world.level.Level level() {
            return cache.getLevel();
        }
    }

    record Release(FreeLevel fl, ServerPlayer player, int minX, int maxX, int minZ, int maxZ, int waitX, int waitZ) {
        static Release of(Move m, Lookup l) {
            ServerPlayer p = m.player;
            if (!m.packet.hasPosition()) return denied(Why.noPosition);
            if (p.isPassenger()) return denied(Why.passenger);
            if (p.isChangingDimension()) return denied(Why.dimensionChange);
            FreeLevel fl = FreeLevel.of(p.level());
            if (fl == null || fl.synchronizedTicks()) return denied(Why.ineligibleLevel);
            AABB now = p.getBoundingBox(), start = m.start;
            double tx = m.packet.getX(p.getX()), tz = m.packet.getZ(p.getZ());
            if (!Double.isFinite(tx) || !Double.isFinite(tz) || Math.abs(tx) > BORDER || Math.abs(tz) > BORDER)
                return denied(Why.invalidPosition);
            double px = p.getX(), pz = p.getZ();
            double minX = Math.min(start.minX, Math.min(now.minX, now.minX + tx - px)) - MARGIN;
            double maxX = Math.max(start.maxX, Math.max(now.maxX, now.maxX + tx - px)) + MARGIN;
            double minZ = Math.min(start.minZ, Math.min(now.minZ, now.minZ + tz - pz)) - MARGIN;
            double maxZ = Math.max(start.maxZ, Math.max(now.maxZ, now.maxZ + tz - pz)) + MARGIN;
            if (!(maxX - minX <= 160 && maxZ - minZ <= 160)) return denied(Why.wideFootprint);
            int x0 = Mth.floor(minX) >> 4, x1 = Mth.floor(maxX) >> 4;
            int z0 = Mth.floor(minZ) >> 4, z1 = Mth.floor(maxZ) >> 4;
            // Off-footprint lookups stay safe because keep() also holds the waited chunk's surroundings.
            if (l.x < x0 || l.x > x1 || l.z < z0 || l.z > z1) count(Why.offFootprint);
            return new Release(fl, p, x0 >> 2, x1 >> 2, z0 >> 2, z1 >> 2, l.x >> 2, l.z >> 2);
        }

        private static Release denied(Why why) {
            count(why);
            return null;
        }

        Set<Region> keep() {
            Set<Region> keep = Collections.newSetFromMap(new IdentityHashMap<>());
            for (int x = minX; x <= maxX; x++) for (int z = minZ; z <= maxZ; z++)
                keep.add(fl.land.owner(Land.key(x, z)));
            for (int x = waitX - 1; x <= waitX + 1; x++) for (int z = waitZ - 1; z <= waitZ + 1; z++)
                keep.add(fl.land.owner(Land.key(x, z)));
            if (player instanceof FreeEntity e) {
                RegionData owner = e.rustcore$zone();
                if (owner != null) keep.add(owner.region);
            }
            return keep;
        }

        static boolean canRelease(List<RegionData> live, Set<Region> keep) {
            for (RegionData d : live)
                if (!d.region.retired() && !d.region.frozen() && !keep.contains(d.region)) return true;
            return false;
        }
    }

    private ChunkWait() {}
}
