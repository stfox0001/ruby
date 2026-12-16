package rustcore.mixin.ordered;

import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.level.levelgen.ThreadSafeLegacyRandomSource;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.ordered.Ordered;

/**
 * audit only (OrderedPlugin): throws on a random draw while Ordered.inPrecompute() (plan 7), so a gather or precompute that would
 * take a number from a game random is found at once. The three bit sources draw everything through next(int); Xoroshiro has its
 * own methods. Seeding (setSeed, fork) is not a draw and is not guarded. Owner: part A.
 * Not covered here: rustcore's own RegionRandom and LockedRandom (their owners add the same one-line check).
 */
@Mixin({LegacyRandomSource.class, XoroshiroRandomSource.class, SingleThreadedRandomSource.class, ThreadSafeLegacyRandomSource.class})
public abstract class RandomGuardMixin {
    /** The bit sources' next(int), named in all three namings by hand: the method is declared on BitRandomSource. */
    @Inject(method = {"next(I)I", "m_64707_(I)I", "method_43156(I)I"}, at = @At("HEAD"), remap = false)
    private void rustcore$guardBits(CallbackInfoReturnable<?> cir) {
        guard();
    }

    @Inject(method = {"nextInt()I", "nextInt(I)I", "nextLong()J", "nextBoolean()Z", "nextFloat()F", "nextDouble()D", "nextGaussian()D"}, at = @At("HEAD"))
    private void rustcore$guard(CallbackInfoReturnable<?> cir) {
        guard();
    }

    private static void guard() {
        if (Ordered.inPrecompute()) throw new IllegalStateException("ruby ordered: a random number was drawn while precomputing on " + Thread.currentThread().getName());
    }
}
