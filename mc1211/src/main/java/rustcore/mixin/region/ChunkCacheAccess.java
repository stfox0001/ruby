package rustcore.mixin.region;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(ServerChunkCache.class)
public interface ChunkCacheAccess {
    @Accessor("mainThread")
    Thread rustcore$mainThread();

    @Mutable
    @Accessor("mainThread")
    void rustcore$mainThread(Thread thread);

    @Invoker("getVisibleChunkIfPresent")
    ChunkHolder rustcore$holder(long pos);
}
