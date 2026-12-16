package rustcore.mixin;

import java.lang.invoke.VarHandle;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.PathColumn;
import rustcore.ordered.OrderedFlag;

/**
 * The lowest place where blocks change, so that mods which write structures past the chunk are noticed too.
 *
 * <p>Ordered: a copy may be attached on another thread while a block is written here. The write is a plain store into the
 * container and the copy is a volatile field, and a plain store may pass a later volatile load (the JMM allows it, and x86 does it
 * through its store buffer), so this could see no copy while the new copy's fill reads the old cell. The full fence before the load
 * closes that: either the copy is seen here and told, or the fill sees the new cell (PathColumn.Copy.fill fences on its side).
 */
@Mixin(PalettedContainer.class)
abstract class PalettedContainerMixin<T> implements PathColumn.OfContainer {
    @Unique
    private volatile PathColumn.Copy rustcore$copy;

    @Override
    public PathColumn.Copy rustcore$copy() {
        return rustcore$copy;
    }

    @Override
    public void rustcore$copy(PathColumn.Copy copy) {
        rustcore$copy = copy;
    }

    @Inject(method = "getAndSet(ILjava/lang/Object;)Ljava/lang/Object;", at = @At("RETURN"))
    private void rustcore$changed(int index, T state, CallbackInfoReturnable<T> cir) {
        if (OrderedFlag.ON) VarHandle.fullFence();
        PathColumn.Copy copy = rustcore$copy;
        if (copy != null && cir.getReturnValue() != state) PathColumn.changed(copy, index, state);
    }

    @Inject(method = "set(ILjava/lang/Object;)V", at = @At("RETURN"))
    private void rustcore$set(int index, T state, CallbackInfo ci) {
        if (OrderedFlag.ON) VarHandle.fullFence();
        PathColumn.Copy copy = rustcore$copy;
        if (copy != null) PathColumn.changed(copy, index, state);
    }

    @Inject(method = "read", at = @At("RETURN"))
    private void rustcore$read(FriendlyByteBuf buffer, CallbackInfo ci) {
        if (OrderedFlag.ON) VarHandle.fullFence();
        PathColumn.Copy copy = rustcore$copy;
        if (copy != null) PathColumn.changed(copy);
    }
}
