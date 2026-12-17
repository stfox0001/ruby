package rustcore.mixin.free;

import net.minecraft.world.timeline.AttributeTrackSampler;
import org.spongepowered.asm.mixin.Mixin;

/** Keep the day-time argument and its tick id together across region reads. */
@Mixin(AttributeTrackSampler.class)
abstract class AttributeTrackSamplerMixin {}
