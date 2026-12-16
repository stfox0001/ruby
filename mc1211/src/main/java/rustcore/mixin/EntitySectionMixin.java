package rustcore.mixin;

import java.util.Collection;
import java.util.Iterator;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.BoxTable;
import rustcore.Crowd;

@Mixin(EntitySection.class)
abstract class EntitySectionMixin implements Crowd.Section {
    @Shadow
    @Final
    private ClassInstanceMultiMap<EntityAccess> storage;
    @Unique
    private BoxTable rustcore$table;

    @Override
    public BoxTable rustcore$table() {
        return rustcore$table;
    }

    @Override
    public void rustcore$table(BoxTable table) {
        rustcore$table = table;
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void rustcore$added(EntityAccess entity, CallbackInfo ci) {
        if (rustcore$table != null) Crowd.added(this, entity);
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void rustcore$removed(EntityAccess entity, CallbackInfoReturnable<Boolean> cir) {
        if (rustcore$table != null && cir.getReturnValueZ()) Crowd.removed(this, entity);
    }

    @Redirect(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/AbortableIterationConsumer$Continuation;",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ClassInstanceMultiMap;iterator()Ljava/util/Iterator;"))
    private Iterator<EntityAccess> rustcore$all(ClassInstanceMultiMap<EntityAccess> all, AABB box, AbortableIterationConsumer<EntityAccess> consumer) {
        return Crowd.near(this, all, all, null, box);
    }

    @Redirect(method = "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/AbortableIterationConsumer$Continuation;",
        at = @At(value = "INVOKE", target = "Ljava/util/Collection;iterator()Ljava/util/Iterator;"))
    private Iterator<EntityAccess> rustcore$typed(Collection<EntityAccess> list, EntityTypeTest<EntityAccess, EntityAccess> test, AABB box, AbortableIterationConsumer<EntityAccess> consumer) {
        return Crowd.near(this, storage, list, test.getBaseClass(), box);
    }
}
