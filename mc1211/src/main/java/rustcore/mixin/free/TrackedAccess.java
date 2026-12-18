package rustcore.mixin.free;

import java.util.List;
import java.util.Set;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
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

    @Accessor("range")
    int rustcore$trackerBaseRange();

    @Accessor("seenBy")
    Set<ServerPlayerConnection> rustcore$seenBy();

    @Mutable
    @Accessor("seenBy")
    void rustcore$setSeenBy(Set<ServerPlayerConnection> seen);

    @Invoker("getEffectiveRange")
    int rustcore$effectiveRange();

    @Invoker("updatePlayers")
    void rustcore$updatePlayers(List<ServerPlayer> players);
}
