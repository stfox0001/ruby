package rustcore.mixin.free;

import com.mojang.brigadier.ParseResults;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.Threads;

/** Only silent commands confined to this region can skip the STOP. */
@Mixin(Commands.class)
abstract class CommandMixin {
    @Inject(method = "performCommand", at = @At("HEAD"))
    private void rustcore$stopForCommand(ParseResults<CommandSourceStack> parse, String command, CallbackInfo ci) {
        rustcore.free.LandWait.command(true);
        String why = rustcore.free.LocalCommands.whyStop(parse);
        if (why != null) Threads.stopAll(why);
    }

    @Inject(method = "performCommand", at = @At("RETURN"))
    private void rustcore$commandEnds(ParseResults<CommandSourceStack> parse, String command, CallbackInfo ci) {
        rustcore.free.LandWait.command(false);
    }
}
