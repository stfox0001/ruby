package rustcore.free;

import java.util.function.Supplier;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.metrics.MetricCategory;

/**
 * R15: a profiler captured on the Server thread that a region thread may call later (the entity consumer of ServerLevel.tick captures
 * its profiler local). Off region threads every call goes to the original profiler unchanged; on a region thread nothing happens, as
 * the shared ActiveProfiler is not thread-safe and the Server thread uses it at the same time.
 */
public final class RegionProfiler implements ProfilerFiller {
    private final ProfilerFiller target;

    private RegionProfiler(ProfilerFiller target) {
        this.target = target;
    }

    /** The no-op profiler (profiling off) has no state and stays itself. */
    public static ProfilerFiller of(ProfilerFiller target) {
        return target == InactiveProfiler.INSTANCE || target instanceof RegionProfiler ? target : new RegionProfiler(target);
    }

    private static boolean region() {
        return Thread.currentThread() instanceof RegionThread;
    }

    @Override
    public void startTick() {
        if (!region()) target.startTick();
    }

    @Override
    public void endTick() {
        if (!region()) target.endTick();
    }

    @Override
    public void push(String name) {
        if (!region()) target.push(name);
    }

    @Override
    public void push(Supplier<String> name) {
        if (!region()) target.push(name);
    }

    @Override
    public void pop() {
        if (!region()) target.pop();
    }

    @Override
    public void popPush(String name) {
        if (!region()) target.popPush(name);
    }

    @Override
    public void popPush(Supplier<String> name) {
        if (!region()) target.popPush(name);
    }

    @Override
    public void markForCharting(MetricCategory category) {
        if (!region()) target.markForCharting(category);
    }

    @Override
    public void incrementCounter(String name) {
        if (!region()) target.incrementCounter(name);
    }

    @Override
    public void incrementCounter(String name, int count) {
        if (!region()) target.incrementCounter(name, count);
    }

    @Override
    public void incrementCounter(Supplier<String> name) {
        if (!region()) target.incrementCounter(name);
    }

    @Override
    public void incrementCounter(Supplier<String> name, int count) {
        if (!region()) target.incrementCounter(name, count);
    }
}
