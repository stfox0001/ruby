package rustcore.free;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.server.level.ServerLevel;

/** Replays mod hooks injected into ServerChunkCache.tickChunks (which free regions bypass),
 * including ServerCore's per-region ice-and-snow tick counter reset. */
public final class ChunkTickCompat {
    private static final MethodHandle ICE_AND_SNOW = find("servercore$resetIceAndSnowTick");

    private ChunkTickCompat() {}

    private static MethodHandle find(String name) {
        try {
            return MethodHandles.publicLookup().findVirtual(ServerLevel.class, name, MethodType.methodType(void.class));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Invokes mod tickChunks entry hooks at the start of a region's chunk phase. */
    static void startChunks(ServerLevel level) {
        if (ICE_AND_SNOW == null) return;
        try {
            ICE_AND_SNOW.invokeExact(level);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** Redirects ServerCore's ice-and-snow counter reads/writes to per-region state during a region tick. */
    public static int iceGet(Object level, int field) {
        RegionData d = RegionData.current();
        return d != null && d.fl.level == level ? d.iceAndSnow : field;
    }

    public static void iceTake(Object level, int value) {
        RegionData d = RegionData.current();
        if (d != null && d.fl.level == level) d.iceAndSnow = value;
    }
}
