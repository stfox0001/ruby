package rustcore.mixin.free;

import net.minecraft.server.level.ChunkHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.TickingRangeSnap;

/** Part 1e: C2ME's NoOPTickingMap answers ticking ranges from the chunk holders' ticket levels; a change there bumps the version too. */
@Mixin(ChunkHolder.class)
abstract class HolderLevelVersionMixin {
    @Inject(method = "setTicketLevel(I)V", at = @At("HEAD"), require = 1)
    private void rustcore$changed(int level, CallbackInfo ci) {
        TickingRangeSnap.Version.bump();
    }
}
