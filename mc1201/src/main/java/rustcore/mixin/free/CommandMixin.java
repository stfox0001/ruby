package rustcore.mixin.free;

import com.mojang.brigadier.ParseResults;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** Part 1e (plan section 3): a command run by region code (command block, minecart) stops all other regions until its unit ends,
 * unless it only changes land of its own region (LocalCommands). */
@Mixin(Commands.class)
abstract class CommandMixin {
    @Inject(method = "performCommand", at = @At("HEAD"))
    private void rustcore$stopForCommand(ParseResults<CommandSourceStack> parse, String command, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        rustcore.free.LandWait.command(true);
        String why = rustcore.free.LocalCommands.whyStop(parse);
        if (why != null) Threads.stopAll(why);
    }

    @Inject(method = "performCommand", at = @At("RETURN"))
    private void rustcore$commandEnds(ParseResults<CommandSourceStack> parse, String command, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        rustcore.free.LandWait.command(false);
    }
}
