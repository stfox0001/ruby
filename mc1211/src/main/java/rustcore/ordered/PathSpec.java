package rustcore.ordered;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import rustcore.PathRequest;
import sun.misc.Unsafe;

/**
 * Kind PATHSPEC (plan 5.3): a predicted path request (PathRequest.SIZE bytes) and Rust's answer. The use site in PathSearch compares the real request
 * byte for byte and checks the reads before it builds a fresh Path. Frozen interface. Owner: part B.
 *
 * <p>Predicted: a running MeleeAttackGoal whose path timer runs out this tick ({@code ticksUntilNextPathRecalculation <= 1}) and whose
 * target moved at least one block since the last path (the 5 % random case is not guessed). MoveTowardsTargetGoal is not predicted: it
 * asks for a path only in start(), right after canUse() drew random numbers for the place (DefaultRandomPos), which a prediction made
 * before the mob ticks cannot know without replaying the mob's random (plan 5.4).
 *
 * <p>All of it runs on the owner thread except the Rust search in {@link LookBatch#run()}. A spec is used only when its batch's claim is
 * DONE, its item is OK, the request bytes are equal and PathSearch's own check of the reads holds; then it goes through the same trust
 * rules as any Rust answer. At most {@link #MAX_IN_FLIGHT} specs per owner thread exist (about 0.3 MB each).
 */
public final class PathSpec {
    public static final int MAX_IN_FLIGHT = 8;
    private static final int NODE = 44, MAX_PATH = 4096, MAX_READS = 4096, MAX_COLUMNS = 1024;
    private static final Unsafe U = PathRequest.unsafe();
    private static final boolean ON = OrderedFlag.kind(Kind.PATHSPEC);

    // Hit-rate counters, over all threads.
    static final AtomicLong PREDICTED = new AtomicLong(), REFUSED = new AtomicLong(), HITS = new AtomicLong(), NOT_READY = new AtomicLong(),
        FAILED = new AtomicLong(), KEY = new AtomicLong(), CHANGED = new AtomicLong(), UNUSED = new AtomicLong(), FULL = new AtomicLong();

    /** The specs of one owner thread. */
    private static final class Owner {
        final Map<Mob, PathSpec> pending = new IdentityHashMap<>();
        final ArrayDeque<PathSpec> free = new ArrayDeque<>();
        /** Given up but maybe still read by a running batch: back to free once their batch ended. */
        final ArrayDeque<PathSpec> later = new ArrayDeque<>();
        int made;
        long sweptAt = Long.MIN_VALUE;

        PathSpec take() {
            reclaim();
            PathSpec spec = free.poll();
            if (spec == null && made < MAX_IN_FLIGHT) {
                spec = new PathSpec();
                made++;
            }
            return spec;
        }

        void give(PathSpec spec) {
            spec.mob = null;
            if (spec.batch != null && !spec.ended()) {
                later.add(spec);
                return;
            }
            spec.batch = null;
            spec.ready = false;
            java.util.Arrays.fill(spec.keep, null);
            free.add(spec);
        }

        void reclaim() {
            for (int n = later.size(); n > 0; n--) {
                PathSpec spec = later.poll();
                if (spec.ended()) {
                    spec.batch = null;
                    spec.ready = false;
                    java.util.Arrays.fill(spec.keep, null);
                    free.add(spec);
                } else {
                    later.add(spec);
                }
            }
        }

        /** Predictions of earlier ticks are dropped (they would still be correct, but keep memory). */
        void sweep(long now) {
            if (sweptAt == now) return;
            sweptAt = now;
            for (Iterator<PathSpec> it = pending.values().iterator(); it.hasNext(); ) {
                PathSpec spec = it.next();
                if (spec.time == now) continue;
                it.remove();
                UNUSED.incrementAndGet();
                give(spec);
            }
        }
    }

    private static final ThreadLocal<Owner> OWNER = ThreadLocal.withInitial(Owner::new);

    final long request, columns, out, reads;
    int columnsLength;
    /** True while the buffers hold a gathered prediction. */
    boolean ready;
    LookBatch batch;
    int round;
    long item;
    Mob mob;
    long time;
    final Object[] keep = new Object[MAX_COLUMNS];

    private PathSpec() {
        request = U.allocateMemory(PathRequest.SIZE);
        columns = U.allocateMemory(8L * MAX_COLUMNS);
        out = U.allocateMemory((long) NODE * MAX_PATH);
        reads = U.allocateMemory(8 + 16L * MAX_READS);
    }

    /** Its batch ran to the end or was used again (which C does only after the end). */
    boolean ended() {
        int state = batch.claim().state();
        return batch.round != round || state == Claim.DONE || state == Claim.CANCELLED;
    }

    /** Fills a prediction for {@code mob} into the batch; false when the goal is not one that is predicted. */
    public static boolean predict(Mob mob, LookBatch batch) {
        if (!ON || batch.size() == LookBatch.MAX_ITEMS) return false;
        LivingEntity target = due(mob);
        if (target == null) return false;
        Owner owner = OWNER.get();
        long now = mob.level().getGameTime();
        owner.sweep(now);
        PathSpec old = owner.pending.remove(mob);
        if (old != null) owner.give(old);
        PathSpec spec = owner.take();
        if (spec == null) {
            FULL.incrementAndGet();
            return false;
        }
        boolean was = Ordered.inPrecompute();
        Ordered.precompute(true);
        int count;
        try {
            count = PathRequest.predict(mob, target, spec.request, spec.columns, MAX_COLUMNS, spec.keep);
        } finally {
            Ordered.precompute(was);
        }
        if (count <= 0) {
            REFUSED.incrementAndGet();
            owner.give(spec);
            return false;
        }
        spec.columnsLength = count;
        spec.ready = true;
        spec.mob = mob;
        spec.time = now;
        if (!batch.addPath(mob, spec)) {
            spec.batch = null;
            owner.give(spec);
            return false;
        }
        owner.pending.put(mob, spec);
        PREDICTED.incrementAndGet();
        return true;
    }

    /** The target of a running MeleeAttackGoal that will look for a path in the mob's coming tick, or null. */
    private static LivingEntity due(Mob mob) {
        LivingEntity target = mob.getTarget();
        if (target == null || !(mob instanceof rustcore.mixin.ordered.PathSpecMobAccess goals)) return null;
        for (WrappedGoal wrapped : goals.rustcore$goals().getAvailableGoals()) {
            if (!wrapped.isRunning() || !(wrapped.getGoal() instanceof MeleeAttackGoal melee)) continue;
            if (!(melee instanceof rustcore.mixin.ordered.PathSpecMeleeAccess timer)) return null;
            if (timer.rustcore$recalculation() > 1) return null;
            double x = timer.rustcore$pathedX(), y = timer.rustcore$pathedY(), z = timer.rustcore$pathedZ();
            if (!(x == 0 && y == 0 && z == 0) && target.distanceToSqr(x, y, z) < 1.0) return null;
            return target;
        }
        return null;
    }

    /** The native address of the answer when the predicted request equals {@code request} and is still valid, else 0. */
    public long answer(long request) {
        if (!ready || batch == null || batch.round != round || batch.claim().state() != Claim.DONE) return 0;
        if (batch.status(item) != LookBatch.OK || U.getInt(item + LookBatch.ITEM_HEAD + 40) <= 0) return 0;
        for (int i = 0; i < PathRequest.SIZE; i += 8) if (U.getLong(this.request + i) != U.getLong(request + i)) return 0;
        return item + LookBatch.ITEM_HEAD;
    }

    /**
     * The use site (PathSearch, owner thread): when a prediction for this mob holds for {@code request}, copies its nodes and reads into
     * {@code out} and {@code reads} and returns what NativeLib.path would have returned; else 0. The caller still checks the reads.
     */
    public static int use(Mob mob, long request, long out, long reads) {
        Owner owner = OWNER.get();
        PathSpec spec = owner.pending.remove(mob);
        if (spec == null) return 0;
        try {
            if (spec.batch == null || spec.batch.round != spec.round || spec.batch.claim().state() != Claim.DONE) {
                NOT_READY.incrementAndGet();
                return 0;
            }
            if (spec.batch.status(spec.item) != LookBatch.OK || U.getInt(spec.item + LookBatch.ITEM_HEAD + 40) <= 0) {
                FAILED.incrementAndGet();
                return 0;
            }
            long body = spec.answer(request);
            if (body == 0) {
                KEY.incrementAndGet();
                return 0;
            }
            int answer = U.getInt(body + 40);
            U.copyMemory(spec.out, out, (long) NODE * (answer & 0xFFFF));
            long count = U.getLong(spec.reads);
            U.copyMemory(spec.reads, reads, 8 + 16 * count);
            return answer;
        } finally {
            owner.give(spec);
        }
    }

    /** A used prediction whose reads held. */
    public static void hit() {
        HITS.incrementAndGet();
    }

    /** A prediction matched the request, but something it read has changed since. */
    public static void changed() {
        CHANGED.incrementAndGet();
    }

    /** One line for the report: the hit rate decides whether pathspec stays opt-in (plan 5.3). */
    public static String report() {
        long predicted = PREDICTED.get(), hits = HITS.get();
        return String.format(java.util.Locale.ROOT,
            "pathspec predicted=%d hits=%d (%.1f%%) notReady=%d failed=%d otherRequest=%d changed=%d unused=%d refused=%d full=%d", predicted, hits,
            predicted == 0 ? 0.0 : 100.0 * hits / predicted, NOT_READY.get(), FAILED.get(), KEY.get(), CHANGED.get(), UNUSED.get(), REFUSED.get(), FULL.get());
    }
}
