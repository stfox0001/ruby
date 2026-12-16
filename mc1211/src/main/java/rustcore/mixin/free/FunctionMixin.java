package rustcore.mixin.free;

import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import rustcore.free.Threads;

/**
 * A function run by region code (advancement reward, mod code) stops all other regions until its unit ends, like a command
 * (CommandMixin): function entries call the dispatcher directly and never pass performCommand, and the manager's one context field
 * must not be shared between region threads. 1.21: only execute(CommandFunction, CommandSourceStack) is left (the tick and load tags
 * run through it too); it runs the function through Commands.executeCommandInContext.
 */
@Mixin(ServerFunctionManager.class)
abstract class FunctionMixin {
    @Inject(method = "execute(Lnet/minecraft/commands/functions/CommandFunction;Lnet/minecraft/commands/CommandSourceStack;)V", at = @At("HEAD"))
    private void rustcore$stopForFunction(CommandFunction<CommandSourceStack> function, CommandSourceStack source, org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        Threads.stopAll("function");
    }
}
