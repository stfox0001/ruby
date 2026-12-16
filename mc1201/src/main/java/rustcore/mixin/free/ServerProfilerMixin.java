package rustcore.mixin.free;

import net.minecraft.server.MinecraftServer;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import rustcore.free.RegionThread;

/**
 * R15: region threads do not touch the server's one profiler (an ActiveProfiler under /debug start, /perf start or JFR is not
 * thread-safe and the Server thread uses it at the same time). Level.getProfiler and getProfilerSupplier come here through
 * server::getProfiler. Every other thread gets the field as before.
 */
@Mixin(MinecraftServer.class)
abstract class ServerProfilerMixin {
    @Shadow
    private ProfilerFiller profiler;

    /**
     * @author rustcore
     * @reason R15, per-thread profiler for region threads; a tiny hot getter, an injection would cost a callback object per call
     */
    @Overwrite
    public ProfilerFiller getProfiler() {
        return Thread.currentThread() instanceof RegionThread ? InactiveProfiler.INSTANCE : profiler;
    }
}
