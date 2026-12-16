package rustcore.mixin.free;

import java.util.List;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public interface TrackedAccess {
    @Accessor("entity")
    Entity rustcore$entity();

    @Accessor("serverEntity")
    ServerEntity rustcore$serverEntity();

    @Accessor("lastSectionPos")
    SectionPos rustcore$lastSectionPos();

    @Accessor("lastSectionPos")
    void rustcore$lastSectionPos(SectionPos pos);

    @Invoker("updatePlayers")
    void rustcore$updatePlayers(List<ServerPlayer> players);
}
