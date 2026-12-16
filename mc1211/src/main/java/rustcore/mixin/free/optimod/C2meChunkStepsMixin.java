package rustcore.mixin.free.optimod;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/**
 * C2ME's own chunk system (rewrites-chunk-system): the main thread parts of a chunk getting full, ticking and unloaded. No members: the
 * mixin plugin rewrites the calls (rustcore.free.C2meSteps). Without C2ME the targets are absent (@Pseudo).
 * Priority 1500: after the mixins of C2ME's notickvd module, which puts the sending to players into ServerAccessibleChunkSending.
 */
@Pseudo
@Mixin(priority = 1500, targets = {
    "com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessible",
    "com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessibleChunkSending",
    "com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerBlockTicking",
    "com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk"}, remap = false)
abstract class C2meChunkStepsMixin {}
