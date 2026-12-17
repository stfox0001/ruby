package rustcore;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Everything rustcore needs from the mod loader. The shared code (all of rustcore except rustcore.loader.* and the loader mixins)
 * may only reach the mod loader through this interface. Each loader has one implementation:
 * rustcore.loader.forge.ForgePlatform (Forge 1.20.1) and rustcore.loader.fabric.FabricPlatform.
 * Must not be used by the mixin plugin before the game classes exist (it touches Entity and Block).
 */
public interface Platform {
    /** "forge" or "fabric". */
    String name();

    boolean dedicatedServer();

    /** The server folder (Forge: FMLPaths.GAMEDIR; Fabric: FabricLoader.getGameDir). */
    java.nio.file.Path gameDir();

    /** The mods folder (Forge: FMLPaths.MODSDIR; Fabric: <game>/mods). */
    java.nio.file.Path modsDir();

    /** Ids of all loaded mods, this one included. */
    Collection<String> modIds();

    /**
     * The files of all loaded mods, wherever they were loaded from (the loader and the game included): plain files or folders on the
     * disk. Mods nested in another jar are left out (their jar is listed). Null if a location cannot be told.
     */
    List<java.nio.file.Path> loadedModFiles();

    /**
     * The files among {@link #loadedModFiles} that hold only the loader or the game itself (builtin mods: minecraft, forge, fabricloader,
     * ...), which the mod scan reads only as the class hierarchy. Null if they cannot be told.
     */
    Set<java.nio.file.Path> builtinModFiles();

    /**
     * Item 19: ids of the loaded mods that declare a required dependency on the given mod id (Fabric: "depends" in fabric.mod.json).
     * Forge never needs it (lockstep is never on there), so the default is none.
     */
    default Collection<String> modsDependingOn(String id) {
        return java.util.List.of();
    }

    /** The version of a loaded mod (minecraft, forge, fabricloader too), or null if it is not loaded. */
    String modVersion(String id);

    /** Best-effort mod ID for a runtime class name or jar filename (cold path: exception reporting only), or null if unknown. */
    default String modIdOf(String className, String jarName) {
        return null;
    }

    /** Ids that the loader itself always adds (minecraft, forge, java, fabricloader, ...). */
    Set<String> builtinModIds();

    /** Forge: PartEntity. Fabric: the parts of the dragon, the only multipart entity of vanilla. */
    boolean isPartEntity(Entity entity);

    /** Whether nobody waits for the event of a new fluid source (Forge's BlockEvent.CreateFluidSourceEvent). Fabric has no such event. */
    boolean nobodyListensToNewFluidSources();

    /** Adds every unknown listener that can make fluids solid for a mob (ExpandAbility). Returns whether Custom NPCs listens there. */
    boolean solidFluidListeners(List<String> problems, String[] reviewed);

    /**
     * Whether the state keeps the original answer for path types next to it: Forge lets blocks override it, and fluids too,
     * where it must stay a value that does not depend on the type passed in.
     */
    boolean plainAdjacentPathType(BlockState state) throws ReflectiveOperationException;

    /** The runtime name of a game method, given its Mojang name: SRG on Forge, intermediary on Fabric. Only for the names in Names. */
    String method(String mojang);

    /** Fields of the game have names with this start at runtime: f_ (SRG) or field_ (intermediary). */
    String gameFieldPrefix();

    /** The thread group for region workers. Forge treats threads outside SidedThreadGroups.SERVER as client threads. */
    ThreadGroup serverThreadGroup();

    /** The side the loader thinks the current thread is on, and the server side; equal on a server thread. */
    Object effectiveSide();

    Object serverSide();

    /** Forge's per entity timings (TimeTracker.ENTITY_UPDATE). */
    boolean entityTimingsOn();

    /** Forge's removeErroringEntities option. */
    boolean removesErroringEntities();

    /** A file of any mod as the mod ships it. */
    InputStream openModFile(String file) throws IOException;

    /** For each class and interface, the classes of mods directly below it. */
    Map<String, List<String>> subclassIndex();

    /** Whether a call on this game class (internal name) uses the world. */
    boolean worldClass(String owner);

    /** Methods that Forge adds to game classes. Fabric gives the vanilla answer. */
    /** NeoForge may force natural spawning in a candidate chunk. */
    boolean shouldForceTicks(net.minecraft.server.level.DistanceManager manager, long chunk);

    /** Pinning: whether a ticket of this type force-loads its chunk. Vanilla: /forceload. Forge: also ForgeChunkManager. */
    boolean forcingTicket(net.minecraft.server.level.TicketType type);

    /** Only entries whose read does not mutate the cache may be locked per file on region threads. Vanilla caches a missing file as Optional.empty(). */
    default boolean savedDataReadOnly(Map<net.minecraft.world.level.saveddata.SavedDataType<?>, java.util.Optional<net.minecraft.world.level.saveddata.SavedData>> cache,
            net.minecraft.world.level.saveddata.SavedDataType<?> name) {
        return cache.containsKey(name);
    }

    /** Forge: BlockEntity.onLoad. Vanilla has none. */
    void onLoad(net.minecraft.world.level.block.entity.BlockEntity block);

    /** Forge: getStepHeight (with the step height attribute). Vanilla: maxUpStep. */
    float stepHeight(net.minecraft.world.entity.Mob mob);

    /** Tracked by its level (region.Tracked, kept by mixin.region.TrackingMixin on both loaders), so only right while the region hooks are in. */
    boolean isAddedToWorld(Entity entity);

    /** Forge: isMultipartEntity. Fabric: the dragon, and mod entities whose fields may hold parts (FabricPlatform, a safe guess). */
    boolean isMultipartEntity(Entity entity);

    /**
     * Exactly whether Level.getEntities(except, box, predicate) also returns this entity's parts (ordered Colliders). Forge:
     * isMultipartEntity, as its patched getEntities walks getParts. Fabric: vanilla's {@code instanceof EnderDragon}, not the regions
     * guess of {@link #isMultipartEntity}.
     */
    default boolean partsInEntitySearch(Entity entity) {
        return isMultipartEntity(entity);
    }

    /**
     * Whether a class (internal name) belongs to another loader copy of rustcore in the same jar, for example rustcore/fabric1201/**
     * seen from the Forge copy, or rustcore/** seen from the Fabric copy. Scans of the mod files skip those, so that each copy sees
     * exactly the classes the single-loader jar had. NativeLib is shared by all copies.
     */
    static boolean otherCopy(String internalName) {
        if (!internalName.startsWith("rustcore/") || internalName.equals("rustcore/NativeLib")) return false;
        String own = Platform.class.getName().replace('.', '/');
        own = own.substring(0, own.length() - "Platform".length());
        if (!internalName.startsWith(own)) return true;
        return internalName.substring(own.length()).matches("(forge|neoforge|fabric)[0-9]+/.*");
    }

    static Platform get() {
        return Holder.INSTANCE;
    }

    final class Holder {
        static final Platform INSTANCE = find();

        private Holder() {}

        /** Each loader copy of rustcore only contains its own implementation, so the first one that exists is the right one. */
        private static Platform find() {
            for (String name : new String[] {"rustcore.loader.forge.ForgePlatform", "rustcore.loader.fabric.FabricPlatform"}) {
                try {
                    return (Platform) Class.forName(name, true, Platform.class.getClassLoader()).getDeclaredConstructor().newInstance();
                } catch (ClassNotFoundException e) {
                    // The other loader.
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("ruby: cannot start " + name, e);
                }
            }
            throw new IllegalStateException("ruby: no loader platform in this jar");
        }
    }
}
