package rustcore.mixin.free;

import java.util.Set;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import rustcore.free.ChunkWait;
import rustcore.free.LandWait;
import rustcore.free.MovePushback;

/** Teleports inside a level wait for their land before they begin (LandWait). */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class TeleportConnectionMixin {
    @Shadow public ServerPlayer player;
    @Shadow private double lastGoodX;
    @Shadow private double lastGoodY;
    @Shadow private double lastGoodZ;
    @Shadow private static double clampHorizontal(double x) { throw new AssertionError(); }
    @Shadow private static double clampVertical(double y) { throw new AssertionError(); }
    @Shadow public abstract void teleport(double x, double y, double z, float yaw, float pitch);

    @Unique private Thread rustcore$moveCorrectionThread;

    @Inject(method = "handleMovePlayer", at = @At("HEAD"))
    private void rustcore$beginMove(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        ChunkWait.beginMove(player, packet);
    }

    @Inject(method = "handleMovePlayer", at = @At("RETURN"))
    private void rustcore$endMove(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        ChunkWait.endMove(player, packet);
    }

    // After vanilla's thread, client-load, teleport, passenger, sleep and speed checks; before jump/move.
    @Inject(method = "handleMovePlayer", at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
        target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;lastGoodX:D"),
        cancellable = true, require = 1)
    private void rustcore$rejectUnreadyMove(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        if (!packet.hasPosition() || !MovePushback.applies(player)) return;
        ServerPlayer moving = player;
        double x = clampHorizontal(packet.getX(moving.getX()));
        double y = clampVertical(packet.getY(moving.getY()));
        double z = clampHorizontal(packet.getZ(moving.getZ()));
        if (!MovePushback.shouldReject(moving, x, y, z, lastGoodX, lastGoodY, lastGoodZ)) return;

        rustcore$moveCorrectionThread = Thread.currentThread();
        try {
            teleport(moving.getX(), moving.getY(), moving.getZ(), moving.getYRot(), moving.getXRot());
            MovePushback.recorded(moving);
        } finally {
            rustcore$moveCorrectionThread = null;
            // Cancellable injection returns without traversing vanilla's original RETURN sites.
            ChunkWait.endMove(moving, packet);
        }
        ci.cancel();
    }

    @Inject(method = "teleport(Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V", at = @At("HEAD"))
    private void rustcore$land(PositionMoveRotation move, Set<Relative> relative, CallbackInfo ci) {
        // This single absolute correction must not wait for land; all other teleports are unchanged.
        if (rustcore$moveCorrectionThread == Thread.currentThread() && relative.isEmpty()
            && move.position().x == player.getX() && move.position().y == player.getY() && move.position().z == player.getZ()) {
            rustcore$moveCorrectionThread = null;
            return;
        }
        var destination = PositionMoveRotation.calculateAbsolute(PositionMoveRotation.of(player), move, relative).position();
        LandWait.before(player.level(), destination.x, destination.z);
    }
}
