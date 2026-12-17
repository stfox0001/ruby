package rustcore.mixin.free;

import net.minecraft.commands.CommandFunction;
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
 * must not be shared between region threads. 1.20.2: the 2-arg execute delegates here.
 */
@Mixin(ServerFunctionManager.class)
abstract class FunctionMixin {
    @Inject(method = "execute(Lnet/minecraft/commands/CommandFunction;Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/server/ServerFunctionManager$TraceCallbacks;Lnet/minecraft/nbt/CompoundTag;)I", at = @At("HEAD"))
    private void rustcore$stopForFunction(CommandFunction function, CommandSourceStack source, ServerFunctionManager.TraceCallbacks tracer, net.minecraft.nbt.CompoundTag arguments, CallbackInfoReturnable<Integer> cir) {
        Threads.stopAll("function");
    }
}
