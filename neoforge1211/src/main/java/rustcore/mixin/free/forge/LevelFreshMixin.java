package rustcore.mixin.free.forge;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.FreeLevel;

/** NeoForge only: addFreshBlockEntities and its two lists are NeoForge's (Level, unchanged from Forge 1.20.1). Vanilla (Fabric) adds tickers one by one through addBlockEntityTicker (free.LevelMixin). */
@Mixin(Level.class)
abstract class LevelFreshMixin implements rustcore.free.FreshLists {
    @Shadow(remap = false)
    @Final
    private ArrayList<BlockEntity> freshBlockEntities;

    @Shadow(remap = false)
    @Final
    private ArrayList<BlockEntity> pendingFreshBlockEntities;

    @Inject(method = "addFreshBlockEntities", at = @At("HEAD"), cancellable = true, remap = false)
    private void rustcore$fresh(Collection<BlockEntity> list, CallbackInfo ci) {
        FreeLevel fl = FreeLevel.of(this);
        if (fl == null) return;
        fl.addFresh(list);
        ci.cancel();
    }

    /** The late install of free regions (rustcore.free.LateStart): what waits for onLoad moves into the regions. */
    @Override
    public List<BlockEntity> rustcore$fresh() {
        List<BlockEntity> all = new ArrayList<>(freshBlockEntities);
        all.addAll(pendingFreshBlockEntities);
        return all;
    }

    @Override
    public void rustcore$clearFresh() {
        freshBlockEntities.clear();
        pendingFreshBlockEntities.clear();
    }
}
