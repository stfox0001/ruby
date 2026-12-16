package rustcore.loader.forge;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.TagsUpdatedEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import rustcore.Mode;
import rustcore.RustCore;

/**
 * Entry point on NeoForge 1.21.1. Only passes NeoForge's events on to rustcore.RustCore, as the Forge 1.20.1 class did. The package and
 * class name stay those of Forge 1.20.1 (rustcore.Platform looks for rustcore.loader.forge.ForgePlatform).
 */
@Mod("ruby")
public final class RustCoreForge {
    public RustCoreForge() {
        RustCore.LOG.info("[ruby] loaded on NeoForge, mode {}", Mode.CURRENT);
        NeoForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void start(ServerAboutToStartEvent event) {
        RustCore.start();
    }

    @SubscribeEvent
    public void started(ServerStartedEvent event) {
        RustCore.started(event.getServer());
    }

    @SubscribeEvent
    public void commands(RegisterCommandsEvent event) {
        RustCore.commands(event.getDispatcher());
    }

    @SubscribeEvent
    public void tags(TagsUpdatedEvent event) {
        // NeoForge also posts this on the client thread for the tags packet (singleplayer/LAN: same JVM as the server).
        if (event.getUpdateCause() != TagsUpdatedEvent.UpdateCause.SERVER_DATA_LOAD) return;
        RustCore.tags();
    }

    /** Forge 1.20.1: TickEvent.ServerTickEvent with phase END. NeoForge posts ServerTickEvent.Post at the same place (end of tickServer). */
    @SubscribeEvent
    public void tick(ServerTickEvent.Post event) {
        RustCore.tick(event.getServer());
    }

    @SubscribeEvent
    public void stop(ServerStoppedEvent event) {
        RustCore.stop();
    }
}
