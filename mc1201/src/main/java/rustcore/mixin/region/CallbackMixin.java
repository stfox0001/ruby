package rustcore.mixin.region;

import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntitySection;
import org.spongepowered.asm.mixin.Unique;
import rustcore.cells.Cells;
import rustcore.cells.Quiet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.region.Phase;
import rustcore.region.Region;
import rustcore.region.Why;

/** An entity goes to another section or leaves the level. */
@Mixin(targets = "net.minecraft.world.level.entity.PersistentEntitySectionManager$Callback")
abstract class CallbackMixin<T extends EntityAccess> implements EntityInLevelCallback {
    @Shadow
    @Final
    private T entity;
    @Shadow
    private long currentSectionKey;
    @Shadow
    private EntitySection<T> currentSection;

    @Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
    private void rustcore$section(CallbackInfo ci) {
        if (!Phase.active || SectionPos.asLong(entity.blockPosition()) == currentSectionKey) return;
        if (Phase.cellWave && rustcore$quiet()) {
            Cells.quietMove();
            return;
        }
        Region r = Phase.stop(Why.SECTION);
        if (r == null) return;
        ci.cancel();
        try {
            onMove();
        } finally {
            r.leave();
        }
    }

    /**
     * Cells: a move between two sections of the own cell changes no shared structure when the old section keeps other entities, the new
     * one exists already and both have the same status. Then only the contents of two own sections change, which other cells read only
     * after stopping this one. Entities with dynamic game event listeners change listener registries of chunks, so they always stop.
     */
    @Unique
    private boolean rustcore$quiet() {
        Region r = Phase.region();
        if (r == null || !r.cells() || r.exclusive() || !(entity instanceof Entity real) || !(real.level() instanceof net.minecraft.server.level.ServerLevel) || Quiet.listens(real.getClass())) return false;
        int x = real.getBlockX(), z = real.getBlockZ();
        if (!r.ownsBlock(x, z) || currentSection.size() < 2) return false;
        EntitySection<?> next = ((EntityManagerAccess) ((ServerLevelAccess) real.level()).rustcore$manager()).rustcore$sections().getSection(SectionPos.asLong(real.blockPosition()));
        return next != null && next.getStatus() == currentSection.getStatus();
    }

    @Inject(method = "onRemove", at = @At("HEAD"), cancellable = true)
    private void rustcore$remove(Entity.RemovalReason reason, CallbackInfo ci) {
        Region r = Phase.stop(Why.REMOVE);
        if (r == null) return;
        ci.cancel();
        try {
            onRemove(reason);
        } finally {
            r.leave();
        }
    }
}
