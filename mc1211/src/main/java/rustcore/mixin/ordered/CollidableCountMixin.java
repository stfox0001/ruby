package rustcore.mixin.ordered;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.ordered.Colliders;

/**
 * C2: collidable counts on EntitySection.add and remove (plan 5.1). Only with kind COLLIDERS (OrderedPlugin). Owner: part A.
 * The counts are changed by whoever adds or removes (the thread that owns the entity); Colliders keeps the per-level list.
 */
@Mixin(EntitySection.class)
public abstract class CollidableCountMixin implements Colliders.Section {
    @Unique
    private volatile int rustcore$collidable;
    @Unique
    private volatile long rustcore$key;
    @Unique
    private volatile Object rustcore$holder;

    @Override
    public int rustcore$collidable() {
        return rustcore$collidable;
    }

    @Override
    public void rustcore$collidable(int count) {
        rustcore$collidable = count;
    }

    @Override
    public long rustcore$key() {
        return rustcore$key;
    }

    @Override
    public void rustcore$key(long key) {
        rustcore$key = key;
    }

    @Override
    public Object rustcore$holder() {
        return rustcore$holder;
    }

    @Override
    public void rustcore$holder(Object holder) {
        rustcore$holder = holder;
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void rustcore$countAdded(EntityAccess entity, CallbackInfo ci) {
        if (entity instanceof Entity e) Colliders.added(this, e);
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void rustcore$countRemoved(EntityAccess entity, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && entity instanceof Entity e) Colliders.removed(this, e);
    }
}
