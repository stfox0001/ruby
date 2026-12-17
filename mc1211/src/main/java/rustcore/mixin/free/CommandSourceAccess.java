package rustcore.mixin.free;

import net.minecraft.commands.CommandSourceStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** True for a source whose output is switched off (withSuppressedOutput): its command sends nothing to players. */
@Mixin(CommandSourceStack.class)
public interface CommandSourceAccess {
    @Accessor("silent")
    boolean rustcore$silent();
}
