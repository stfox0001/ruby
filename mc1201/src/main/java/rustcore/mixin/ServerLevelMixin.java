package rustcore.mixin;

import java.util.List;
import java.util.function.Supplier;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import rustcore.Crowd;

@Mixin(ServerLevel.class)
abstract class ServerLevelMixin extends Level {
    private ServerLevelMixin(WritableLevelData data, ResourceKey<Level> key, RegistryAccess access, Holder<DimensionType> type, Supplier<ProfilerFiller> profiler, boolean client, boolean debug, long seed, int updates) {
        super(data, key, access, type, profiler, client, debug, seed, updates);
    }

    /** Nobody overrides this default method of EntityGetter in vanilla, so this adds an override. Plugin applies it in no mode (N18). */
    @Override
    public <T extends LivingEntity> T getNearestEntity(List<? extends T> list, TargetingConditions conditions, LivingEntity self, double x, double y, double z) {
        return Crowd.nearest(list, conditions, self, x, y, z);
    }
}
