package rustcore.mixin.free;

import org.spongepowered.asm.mixin.Mixin;

/** Plugin protects the shared dimension value, not positional biome lookups. */
@Mixin(targets = "net.minecraft.world.attribute.EnvironmentAttributeSystem$ValueSampler")
abstract class EnvironmentValueMixin {}
