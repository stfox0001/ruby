package rustcore.mixin.free;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.RandomSequence;
import net.minecraft.world.RandomSequences;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import rustcore.free.LockedRandom;

/**
 * Part 1e: the loot random sequences belong to the whole server (one object for all levels). Every mob death and block drop calls
 * level.getRandomSequence on its region thread, which fills a HashMap on first use and draws from one random source per sequence. When
 * the region threads start (rustcore.free.Global) the map becomes concurrent (same content) and from then on each draw holds the lock of
 * its source. Until then, and without free regions (single player, a server where they never start), nothing changes.
 * get() returns a new wrapper on every call, so the lock is made once per RandomSequence (the shared source), never per returned wrapper.
 */
@Mixin(RandomSequences.class)
abstract class RandomSequencesMixin implements rustcore.free.SafeSequences {
    @Shadow
    @Final
    @Mutable
    private Map<ResourceLocation, RandomSequence> sequences;

    @Unique
    private Map<RandomSequence, RandomSource> rustcore$locked;

    /** Server thread, when the region threads start (before any of them runs); once. */
    @Override
    public void rustcore$makeSafe() {
        if (rustcore$locked != null) return;
        sequences = new ConcurrentHashMap<>(sequences);
        rustcore$locked = new ConcurrentHashMap<>();
    }

    @Redirect(method = "get", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/RandomSequence;random()Lnet/minecraft/util/RandomSource;"))
    private RandomSource rustcore$lockedRandom(RandomSequence sequence) {
        Map<RandomSequence, RandomSource> locked = rustcore$locked;
        if (locked == null) return sequence.random();
        return locked.computeIfAbsent(sequence, s -> new LockedRandom(s.random()));
    }
}
