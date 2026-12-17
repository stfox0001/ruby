package rustcore.mixin;

import java.util.Iterator;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.Crowd;

/**
 * The untyped search of EntitySection, apart from EntitySectionMixin: Lithium's alloc.entity_iteration redirects the same iterator
 * call with require = 1, so Plugin leaves this one out when that mixin is present (Lithium then wins on every loader and version).
 */
@Mixin(EntitySection.class)
abstract class EntitySectionAllMixin {
    @Redirect(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/AbortableIterationConsumer$Continuation;",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ClassInstanceMultiMap;iterator()Ljava/util/Iterator;"))
    private Iterator<EntityAccess> rustcore$all(ClassInstanceMultiMap<EntityAccess> all, AABB box, AbortableIterationConsumer<EntityAccess> consumer) {
        return Crowd.near((Crowd.Section) this, all, all, null, box);
    }
}
