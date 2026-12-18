package rustcore.mixin.free;

import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;
import net.minecraft.world.level.border.BorderChangeListener;
import net.minecraft.world.level.border.WorldBorder;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Global;
import rustcore.free.Optimod;

/**
 * Synchronizes Lithium/Canary world-border listener WeakHashMaps when region threads are active.
 * WeakHashMap mutates on access and corrupts under concurrent writes; callbacks snapshot and clear
 * under the lock, then invoke listeners outside the lock to avoid lock-order deadlocks.
 */
@Pseudo
@Mixin(targets = {"me.jellysquid.mods.lithium.common.world.listeners.WorldBorderListenerOnceMulti",
        "net.caffeinemc.mods.lithium.common.world.listeners.WorldBorderPositionListenerMulti",
        "com.abdelaziz.canary.common.world.listeners.WorldBorderListenerOnceMulti"}, remap = false)
abstract class BorderListenersMixin {
    @Shadow
    @Final
    private WeakHashMap<Object, Object> delegate;

    private List<Object> rustcore$takeAll() {
        synchronized (this) {
            List<Object> now = new ArrayList<>(delegate.keySet());
            delegate.clear();
            return now;
        }
    }

    @Inject(method = "add", at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$add(@Coerce Object listener, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        synchronized (this) {
            delegate.put(listener, null);
        }
        ci.cancel();
    }

    @Inject(method = "onAreaReplaced", at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$replaced(WorldBorder border, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) Optimod.borderReplaced(l, border);
    }

    @Inject(method = {"onBorderSizeSet", "m_6312_", "method_11934"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$sizeSet(WorldBorder border, double size, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) ((BorderChangeListener) l).onBorderSizeSet(border, size);
    }

    @Inject(method = {"onBorderSizeLerping", "m_6689_", "method_11931"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$sizeLerping(WorldBorder border, double from, double to, long time, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) ((BorderChangeListener) l).onBorderSizeLerping(border, from, to, time);
    }

    @Inject(method = {"onBorderCenterSet", "m_7721_", "method_11930"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$centerSet(WorldBorder border, double x, double z, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) ((BorderChangeListener) l).onBorderCenterSet(border, x, z);
    }

    @Inject(method = {"onBorderSetWarningTime", "m_5904_", "method_11932"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$warningTime(WorldBorder border, int time, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) ((BorderChangeListener) l).onBorderSetWarningTime(border, time);
    }

    @Inject(method = {"onBorderSetWarningBlocks", "m_5903_", "method_11933"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$warningBlocks(WorldBorder border, int blocks, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) ((BorderChangeListener) l).onBorderSetWarningBlocks(border, blocks);
    }

    @Inject(method = {"onBorderSetDamagePerBlock", "m_6315_", "method_11929"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$damagePerBlock(WorldBorder border, double damage, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) ((BorderChangeListener) l).onBorderSetDamagePerBlock(border, damage);
    }

    @Inject(method = {"onBorderSetDamageSafeZOne", "m_6313_", "method_11935"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void rustcore$damageSafeZone(WorldBorder border, double zone, CallbackInfo ci) {
        if (!Global.threadsOn()) return;
        ci.cancel();
        for (Object l : rustcore$takeAll()) ((BorderChangeListener) l).onBorderSetDamageSafeZOne(border, zone);
    }
}
