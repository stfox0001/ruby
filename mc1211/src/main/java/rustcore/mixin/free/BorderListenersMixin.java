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
 * T8 / optimod item 3: the world border listener of the Lithium family (mixin.util.world_border_listener; Radium and Harium name it
 * me.jellysquid...WorldBorderListenerOnceMulti, Canary com.abdelaziz.canary..., Lithium 0.15.x for 1.21.1 (Fabric and NeoForge)
 * net.caffeinemc...WorldBorderPositionListenerMulti with the same field delegate and the same methods) keeps its listeners in a plain WeakHashMap. Block entities on every
 * region thread add to it at once (hoppers' inventory caches), which loops forever inside WeakHashMap.resize; a WeakHashMap also
 * changes itself on every access (stale entries), so every use takes the listener's lock.
 * <p>
 * Every walk (onAreaReplaced and the 7 BorderChangeListener callbacks) copies the keys and clears the map under the lock, then calls
 * the same method on each listener outside it, so no lock is held while listeners run (no lock-order risk). The original walks, then
 * clears; the result is the same set of calls and an empty map, also for the callbacks that do nothing for the listeners. Free mode
 * only, once the region threads started (Global.threadsOn): until then, and where they never start, the mod's own code runs unchanged. Targets are named in all three namings (Mojang for development,
 * SRG for Forge, intermediary for Fabric); without one of the mods this mixin has no target.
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
