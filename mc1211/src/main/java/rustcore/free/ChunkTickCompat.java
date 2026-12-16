package rustcore.free;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.server.level.ServerLevel;

/**
 * Free regions never call ServerChunkCache.tickChunks (each region ticks its own chunks), so mods' injections into it do not run. The ones
 * whose effect the region chunk part needs are called here, at the same place of the region's chunk part.
 *
 * <p>ServerCore (optimizations.ticking.chunk.random): at the start of tickChunks it draws the level's next ice-and-snow chunk
 * ({@code servercore$resetIceAndSnowTick}, one nextInt(16) from level.random); tickChunk then counts down to it. Without the reset ice and
 * snow would stop forming after the first chunks. S2: the counter itself is kept per region ({@link IceAndSnowRewrite}, {@link #iceGet}).
 */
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

    /** At the start of a region's chunk part, where the original tickChunks starts. */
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

    /** S2 (IceAndSnowRewrite): ServerCore's read of its counter. During a region tick of this level the region's own, else the field's value. */
    public static int iceGet(Object level, int field) {
        RegionData d = RegionData.current();
        return d != null && d.fl.level == level ? d.iceAndSnow : field;
    }

    /** S2: ServerCore's write of its counter; during a region tick of this level it goes to the region's own (the field is written too, unread). */
    public static void iceTake(Object level, int value) {
        RegionData d = RegionData.current();
        if (d != null && d.fl.level == level) d.iceAndSnow = value;
    }
}
