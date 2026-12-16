package rustcore.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.BoxTable;
import rustcore.Boxed;

@Mixin(Entity.class)
abstract class EntityMixin implements Boxed {
    @Unique
    private BoxTable rustcore$table;
    @Unique
    private int rustcore$row;

    @Override
    public BoxTable rustcore$table() {
        return rustcore$table;
    }

    @Override
    public int rustcore$row() {
        return rustcore$row;
    }

    @Override
    public void rustcore$place(BoxTable table, int row) {
        rustcore$table = table;
        rustcore$row = row;
    }

    /** The only place that changes the box. */
    @Inject(method = "setBoundingBox", at = @At("RETURN"))
    private void rustcore$moved(AABB box, CallbackInfo ci) {
        BoxTable table = rustcore$table;
        if (table != null) table.moved(rustcore$row, ((Entity) (Object) this).getBoundingBox());
    }
}
