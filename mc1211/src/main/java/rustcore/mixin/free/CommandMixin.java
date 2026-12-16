package rustcore.mixin.free;

import com.mojang.brigadier.ParseResults;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/** Part 1e (plan section 3): a command run by region code (command block, minecart) stops all other regions until its unit ends. */
@Mixin(Commands.class)
abstract class CommandMixin {
    @Inject(method = "performCommand", at = @At("HEAD"))
    private void rustcore$stopForCommand(ParseResults<CommandSourceStack> parse, String command, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) { // 1.21: performCommand returns void
        Threads.stopAll("command");
    }
}
