package rustcore.mixin;

import java.util.Iterator;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.Crowd;

/**
 * Lithium and Radium search for pushable entities with their own loop. Applied after theirs; does nothing without them. For 1.21.1 both
 * (Lithium 0.15.x NeoForge, Radium 0.13.x) name the method lithium$collectPushableEntities; the old name stays for older forks.
 */
@Mixin(value = EntitySection.class, priority = 1500)
abstract class RadiumSectionMixin {
    @Redirect(method = {"collectPushableEntities", "lithium$collectPushableEntities"}, remap = false, require = 0,
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ClassInstanceMultiMap;iterator()Ljava/util/Iterator;", remap = false))
    private Iterator<EntityAccess> rustcore$pushable(ClassInstanceMultiMap<EntityAccess> all, Level level, Entity except, AABB box) {
        return Crowd.near((Crowd.Section) this, all, all, null, box);
    }
}
