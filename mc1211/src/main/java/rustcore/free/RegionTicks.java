package rustcore.free;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.ArrayList;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.function.BiConsumer;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import rustcore.mixin.free.LevelTicksAccess;

/**
 * Stands in ServerLevel.blockTicks or fluidTicks (plan section 7). Each region keeps the containers of its chunks in a LevelTicks of
 * its own, run on its private clock. In lockstep the inherited maps instead hold the whole level:
 * scheduled commands can observe other regions, so they need vanilla's single drain order and budget.
 *
 * <p>Outside lockstep schedule converts the trigger: the caller computed it from the game time it sees, the owner runs on its tick clock, so the delay
 * is kept: owner.tickTime + (trigger - visible). The original tick call only hands over the runner; the regions run it.
 *
 * <p>Tick mailbox (fix, 2026-12-14). A region's LevelTicks and the containers registered in it are written
 * only by a thread that holds the region: its own region thread inside a unit, a region thread that entered it (schedule), or the Server
 * thread holding it (a step for it, the inline turn, the window, the STOP) or while no region runs. Any other writer (the Server thread in
 * a chunk step that reaches a neighbour region, a ModernFix surrogate FULL step run from pollTask, a worker thread) posts the write to the
 * region's {@link TickMail} instead ({@link Mail}); the holder applies the posted writes in post order before its own next write or read
 * of these maps, at the start of the blockTicks and fluidTicks units, in the window, before land changes move ticks, and when the region
 * retires. The owner's path costs one volatile read when nothing was posted.
 */
public final class RegionTicks<T> extends LevelTicks<T> {
    private final FreeLevel fl;
    private final boolean blocks;
    private final boolean shared;
    private final BiConsumer<LevelChunkTicks<T>, ScheduledTick<T>> sharedUpdater;
    volatile BiConsumer<BlockPos, T> runner;
    public long converted;

    @SuppressWarnings("unchecked")
    RegionTicks(FreeLevel fl, boolean blocks, LongPredicate check, Supplier<ProfilerFiller> profiler) {
        super(pos -> check.test(pos) && (!fl.synchronizedTicks()
            || !fl.zoneOfChunk(ChunkPos.getX(pos), ChunkPos.getZ(pos)).region.frozen()), profiler);
        this.fl = fl;
        this.blocks = blocks;
        shared = fl.synchronizedTicks();
        if (shared) {
            // Chunk unpack invokes this listener directly, bypassing schedule(); synchronize against concurrent updates.
            var updater = (BiConsumer<LevelChunkTicks<T>, ScheduledTick<T>>)
                ((LevelTicksAccess) (Object) this).rustcore$chunkScheduleUpdater();
            sharedUpdater = (container, tick) -> {
                synchronized (this) { updater.accept(container, tick); }
            };
        } else sharedUpdater = null;
    }

    @SuppressWarnings("unchecked")
    LevelTicks<T> of(RegionData d) {
        return (LevelTicks<T>) (blocks ? d.blockTicks : d.fluidTicks);
    }

    @SuppressWarnings("unchecked")
    static <T> Long2ObjectMap<LevelChunkTicks<T>> containers(LevelTicks<T> t) {
        return (Long2ObjectMap<LevelChunkTicks<T>>) (Object) ((LevelTicksAccess) t).rustcore$containers();
    }


    static final class Mail {
        static final int SCHEDULE = 0, ADD = 1, REMOVE = 2, CLEAR = 3;
        final int kind;
        final boolean blocks;
        final long chunk;
        final ScheduledTick<?> tick;
        final LevelChunkTicks<?> container;
        final BoundingBox box;

        private Mail(int kind, boolean blocks, long chunk, ScheduledTick<?> tick, LevelChunkTicks<?> container, BoundingBox box) {
            this.kind = kind;
            this.blocks = blocks;
            this.chunk = chunk;
            this.tick = tick;
            this.container = container;
            this.box = box;
        }

        Mail movedTo(RegionData from, RegionData to) {
            if (kind != SCHEDULE || from == to) return this;
            long delta = to.region.clock().tickTime() - from.region.clock().tickTime();
            if (delta == 0) return this;
            ScheduledTick<?> t = tick;
            return new Mail(kind, blocks, chunk, shifted(t, delta), null, null);
        }

        private static <U> ScheduledTick<U> shifted(ScheduledTick<U> t, long delta) {
            return new ScheduledTick<>(t.type(), t.pos(), t.triggerTick() + delta, t.priority(), t.subTickOrder());
        }
    }

    /** True if the calling thread may mutate d's maps directly without posting to the mailbox.
     * Region threads never block for another region here; non-owned add/remove/clear go to the mailbox. */
    private static boolean holds(RegionData d) {
        RegionThread t = Threads.regionThread();
        if (t == null) return Global.mayWrite(d.region);
        if (t.data != d) return false;
        Threads.touch(d);
        return true;
    }

    static void drainMail(RegionData d) {
        TickMail<Mail> mail = d.tickMail;
        if (mail.isEmpty()) return;
        Mail m;
        while ((m = mail.poll()) != null) (m.blocks ? d.fl.blockTicks : d.fl.fluidTicks).apply(d, m);
    }

    static void drainAll(FreeLevel fl) {
        for (int pass = 0; pass < 8; pass++) {
            boolean any = false;
            for (RegionData d : fl.all()) {
                if (d.tickMail.isEmpty()) continue;
                any = true;
                drainMail(d);
            }
            if (!any) return;
        }
    }

    /** Writes waiting in this level's mailboxes, for the report. */
    static int pending(FreeLevel fl) {
        int n = 0;
        for (RegionData d : fl.all()) n += d.tickMail.size();
        return n;
    }

    @SuppressWarnings("unchecked")
    private void apply(RegionData d, Mail m) {
        if (m.kind == Mail.CLEAR) {
            of(d).clearArea(m.box);
            return;
        }
        int cx = ChunkPos.getX(m.chunk), cz = ChunkPos.getZ(m.chunk);
        RegionData now = fl.zoneOfChunk(cx, cz);
        if (now != d) {
            write(now, m.movedTo(d, now));
            return;
        }
        switch (m.kind) {
            case Mail.SCHEDULE -> of(d).schedule((ScheduledTick<T>) m.tick);
            case Mail.ADD -> of(d).addContainer(new ChunkPos(cx, cz), (LevelChunkTicks<T>) m.container);
            default -> removeIn(d, new ChunkPos(cx, cz));
        }
    }

    private void write(RegionData d, Mail m) {
        if (holds(d)) {
            drainMail(d);
            apply(d, m);
        } else {
            post(d, m);
        }
    }

    private void post(RegionData d, Mail m) {
        while (!d.tickMail.post(m)) {
            if (m.kind == Mail.CLEAR) {
                for (RegionData x : fl.all()) if (!x.tickMail.closed()) write(x, m);
                return;
            }
            RegionData now = fl.zoneOfChunk(ChunkPos.getX(m.chunk), ChunkPos.getZ(m.chunk));
            // If owners are not yet published after retiring d, park in VOID so the window drain forwards it.
            if (now == d) now = fl.VOID;
            m = m.movedTo(d, now);
            d = now;
            if (holds(d)) {
                drainMail(d);
                apply(d, m);
                return;
            }
        }
    }

    private void mail(RegionData d, Mail m, String site) {
        Global.tickMailed(site);
        post(d, m);
    }

    private void removeIn(RegionData d, ChunkPos pos) {
        LevelTicks<T> t = of(d);
        LevelChunkTicks<T> c = containers(t).get(pos.toLong());
        t.removeContainer(pos);
        if (c != null) ((FreeTicks) c).rustcore$owner(null, 0);
    }

    /** Replays pending mailbox entries in post order so non-holding callers see recently posted ticks. */
    @SuppressWarnings("unchecked")
    private boolean pendingHas(RegionData d, BlockPos pos, T type, boolean has) {
        long chunk = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        boolean removed = false;
        for (Mail m : d.tickMail) {
            if (m.blocks != blocks) continue;
            switch (m.kind) {
                case Mail.SCHEDULE -> {
                    if (!removed && m.tick.type() == type && m.tick.pos().equals(pos)) has = true;
                }
                case Mail.ADD -> {
                    if (m.chunk == chunk) {
                        removed = false;
                        has = ((LevelChunkTicks<T>) m.container).hasScheduledTick(pos, type);
                    }
                }
                case Mail.REMOVE -> {
                    if (m.chunk == chunk) {
                        removed = true;
                        has = false;
                    }
                }
                default -> {
                    if (m.box.isInside(pos)) has = false;
                }
            }
        }
        return has;
    }

    @Override
    public void addContainer(ChunkPos pos, LevelChunkTicks<T> container) {
        if (shared) {
            synchronized (this) {
                super.addContainer(pos, container);
                container.setOnTickAdded(sharedUpdater);
            }
            return;
        }
        ((FreeTicks) container).rustcore$owner(fl, FreeLevel.sectionOfChunk(pos.x, pos.z));
        RegionData d = fl.zoneOfChunk(pos.x, pos.z);
        if (holds(d)) {
            drainMail(d);
            of(d).addContainer(pos, container);
        } else {
            mail(d, new Mail(Mail.ADD, blocks, pos.toLong(), null, container, null), "RegionTicks.addContainer");
        }
    }

    @Override
    public void removeContainer(ChunkPos pos) {
        if (shared) {
            synchronized (this) { super.removeContainer(pos); }
            return;
        }
        RegionData d = fl.zoneOfChunk(pos.x, pos.z);
        if (holds(d)) {
            drainMail(d);
            removeIn(d, pos);
        } else {
            mail(d, new Mail(Mail.REMOVE, blocks, pos.toLong(), null, null, null), "RegionTicks.removeContainer");
        }
    }

    @Override
    public void schedule(ScheduledTick<T> tick) {
        RegionData d = fl.zoneAt(tick.pos().getX(), tick.pos().getZ());
        long visible = fl.level.getGameTime();
        // Enter the owner before reading its clock; never hold the shared monitor while touching an owner.
        Threads.touch(d);
        if (shared) {
            synchronized (this) { super.schedule(tick); }
            return;
        }
        long own = d.region.clock().tickTime();
        RegionThread t = Threads.regionThread();
        boolean entered = t != null && t.data != d;
        if (visible != own) converted++;
        if (visible != own || entered) {
            long sub = entered ? fl.level.nextSubTickCount() : tick.subTickOrder();
            tick = new ScheduledTick<>(tick.type(), tick.pos(), tick.triggerTick() - visible + own, tick.priority(), sub);
        }
        if (t != null || Global.mayWrite(d.region)) {
            drainMail(d);
            of(d).schedule(tick);
        } else {
            mail(d, new Mail(Mail.SCHEDULE, blocks, ChunkPos.asLong(tick.pos().getX() >> 4, tick.pos().getZ() >> 4), tick, null, null), "RegionTicks.schedule");
        }
    }

    @Override
    public void tick(long time, int max, BiConsumer<BlockPos, T> runner) {
        if (shared) {
            if (fl.runsNormally()) super.tick(time, max, runner);
        } else {
            this.runner = runner;
        }
    }

    @Override
    public boolean hasScheduledTick(BlockPos pos, T type) {
        if (shared) {
            synchronized (this) { return super.hasScheduledTick(pos, type); }
        }
        RegionData d = fl.zoneAt(pos.getX(), pos.getZ());
        LevelTicks<T> t = of(d);
        if (d.tickMail.isEmpty()) return t.hasScheduledTick(pos, type);
        // Inside a cell, avoid stopping peer cells to drain; inspect mailbox entries instead.
        RegionThread rt = Threads.regionThread();
        if (!(rt != null && rt.data == d && rt.inCell()) && holds(d)) {
            drainMail(d);
            return t.hasScheduledTick(pos, type);
        }
        return pendingHas(d, pos, type, t.hasScheduledTick(pos, type));
    }

    /** Non-holding non-region threads return false so they never mutate toRunThisTickSet concurrently with the owner. */
    @Override
    public boolean willTickThisTick(BlockPos pos, T type) {
        if (shared) {
            synchronized (this) { return super.willTickThisTick(pos, type); }
        }
        RegionData d = fl.zoneAt(pos.getX(), pos.getZ());
        if (Threads.regionThread() == null && !Global.mayWrite(d.region)) return false;
        return of(d).willTickThisTick(pos, type);
    }

    @Override
    public void clearArea(BoundingBox box) {
        if (shared) {
            synchronized (this) { super.clearArea(box); }
            return;
        }
        for (RegionData d : fl.all()) {
            if (holds(d)) {
                drainMail(d);
                of(d).clearArea(box);
            } else {
                mail(d, new Mail(Mail.CLEAR, blocks, 0L, null, null, box), "RegionTicks.clearArea");
            }
        }
    }

    @Override
    public void copyArea(BoundingBox box, Vec3i offset) {
        copyAreaFrom(this, box, offset);
    }

    /** Collects the ticks of all source regions on the caller's visible time, sorted, then schedules them here (plan: sort first). */
    @Override
    public void copyAreaFrom(LevelTicks<T> source, BoundingBox box, Vec3i offset) {
        List<ScheduledTick<T>> list = new ArrayList<>();
        long visible = fl.level.getGameTime();
        if (source instanceof RegionTicks<T> rs && rs.shared) {
            synchronized (rs) { collect(rs, visible, visible, box, list); }
        } else if (source instanceof RegionTicks<T> rs) {
            for (RegionData d : rs.fl.all()) collect(rs.of(d), d.region.clock().tickTime(), visible, box, list);
        } else {
            collect(source, visible, visible, box, list);
        }
        list.sort(ScheduledTick.DRAIN_ORDER);
        LongSummaryStatistics stats = list.stream().mapToLong(ScheduledTick::subTickOrder).summaryStatistics();
        long min = stats.getMin(), max = stats.getMax();
        for (ScheduledTick<T> t : list) schedule(new ScheduledTick<>(t.type(), t.pos().offset(offset), t.triggerTick(), t.priority(), t.subTickOrder() - min + max + 1L));
    }

    @SuppressWarnings("unchecked")
    private static <T> void collect(LevelTicks<T> from, long clock, long visible, BoundingBox box, List<ScheduledTick<T>> out) {
        LevelTicksAccess a = (LevelTicksAccess) from;
        List<ScheduledTick<T>> raw = new ArrayList<>();
        for (Object o : a.rustcore$alreadyRun()) raw.add((ScheduledTick<T>) o);
        for (Object o : a.rustcore$toRun()) raw.add((ScheduledTick<T>) o);
        Long2ObjectMap<LevelChunkTicks<T>> cs = containers(from);
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                LevelChunkTicks<T> c = cs.get(ChunkPos.asLong(cx, cz));
                if (c != null) c.getAll().forEach(raw::add);
            }
        }
        for (ScheduledTick<T> t : raw) {
            if (!box.isInside(t.pos())) continue;
            out.add(clock == visible ? t : new ScheduledTick<>(t.type(), t.pos(), t.triggerTick() - clock + visible, t.priority(), t.subTickOrder()));
        }
    }

    @Override
    public int count() {
        if (shared) {
            synchronized (this) { return super.count(); }
        }
        int n = 0;
        for (RegionData d : fl.all()) {
            n += of(d).count();
            if (d.tickMail.isEmpty()) continue;
            for (Mail m : d.tickMail) if (m.kind == Mail.SCHEDULE && m.blocks == blocks) n++;
        }
        return n;
    }
}
