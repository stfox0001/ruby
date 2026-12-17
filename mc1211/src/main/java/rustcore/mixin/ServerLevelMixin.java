package rustcore.mixin;

import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import rustcore.Crowd;

@Mixin(ServerLevel.class)
abstract class ServerLevelMixin extends Level implements net.minecraft.server.level.ServerEntityGetter {
    private ServerLevelMixin(WritableLevelData data, ResourceKey<Level> key, RegistryAccess access, Holder<DimensionType> type, boolean client, boolean debug, long seed, int updates) {
        super(data, key, access, type, client, debug, seed, updates);
    }

    /** Nobody overrides this default method of ServerEntityGetter in vanilla, so this adds an override. Plugin applies it in no mode (N18). */
    @Override
    public <T extends LivingEntity> T getNearestEntity(List<? extends T> list, TargetingConditions conditions, LivingEntity self, double x, double y, double z) {
        return Crowd.nearest((ServerLevel) (Object) this, list, conditions, self, x, y, z);
    }
}
