package rustcore.loader.forge;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import rustcore.Mode;
import rustcore.RustCore;

/** Entry point on Forge 1.20.1. Only passes Forge's events on to rustcore.RustCore, as the old @Mod class did. */
@Mod("ruby")
public final class RustCoreForge {
    public RustCoreForge() {
        RustCore.LOG.info("[ruby] loaded on Forge, mode {}", Mode.CURRENT);
        MinecraftForge.EVENT_BUS.register(this);
        // ModList is complete here: with -Druby.scan=on on a dedicated server the mod scan starts now, beside the loading of the other mods.
    }

    @SubscribeEvent
    public void start(ServerAboutToStartEvent event) {
        RustCore.start();
    }

    @SubscribeEvent
    public void started(net.minecraftforge.event.server.ServerStartedEvent event) {
        RustCore.started(event.getServer());
    }

    @SubscribeEvent
    public void commands(RegisterCommandsEvent event) {
        RustCore.commands(event.getDispatcher());
    }

    @SubscribeEvent
    public void tags(TagsUpdatedEvent event) {
        // Forge also posts this on the client thread for the tags packet (singleplayer/LAN: same JVM as the server).
        if (event.getUpdateCause() != TagsUpdatedEvent.UpdateCause.SERVER_DATA_LOAD) return;
        RustCore.tags();
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        RustCore.tick(event.getServer());
    }

    @SubscribeEvent
    public void stop(ServerStoppedEvent event) {
        RustCore.stop();
    }
}
