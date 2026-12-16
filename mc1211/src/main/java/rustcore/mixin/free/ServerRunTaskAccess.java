package rustcore.mixin.free;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The original way the server runs one of its tasks (public on Forge, protected on Fabric): for rustcore.free.WindowQueue. */
@Mixin(MinecraftServer.class)
public interface ServerRunTaskAccess {
    @Invoker("doRunTask")
    void rustcore$doRunTask(TickTask task);
}
