package rustcore;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;

/** Loader abstraction isolating shared rustcore code from Forge/Fabric APIs.
 * Must not be loaded by the mixin plugin before Minecraft classes exist. */
public interface Platform {
    String name();

    boolean dedicatedServer();

    java.nio.file.Path gameDir();

    java.nio.file.Path modsDir();

    Collection<String> modIds();

    /** Top-level files/folders of all loaded mods (nested jars excluded), or null if unavailable. */
    List<java.nio.file.Path> loadedModFiles();

    /** Subset of loadedModFiles containing only the loader and Minecraft itself, or null if unavailable. */
    Set<java.nio.file.Path> builtinModFiles();

    /**
     * Item 19: ids of the loaded mods that declare a required dependency on the given mod id (Fabric: "depends" in fabric.mod.json).
     * Forge never needs it (lockstep is never on there), so the default is none.
     */
    default Collection<String> modsDependingOn(String id) {
        return java.util.List.of();
    }

    String modVersion(String id);

    default String modIdOf(String className, String jarName) {
        return null;
    }

    Set<String> builtinModIds();

    boolean isPartEntity(Entity entity);

    boolean nobodyListensToNewFluidSources();

    boolean solidFluidListeners(List<String> problems, String[] reviewed);

    /** True if the state uses vanilla adjacent-path-type rules without Forge/fluid overrides. */
    boolean plainAdjacentPathType(BlockState state) throws ReflectiveOperationException;

    /** Maps a Mojang method name to its runtime SRG/intermediary name. */
    String method(String mojang);

    String gameFieldPrefix();

    /** Thread group for region workers; Forge treats threads outside SidedThreadGroups.SERVER as client threads. */
    ThreadGroup serverThreadGroup();

    Object effectiveSide();

    Object serverSide();

    boolean entityTimingsOn();

    boolean removesErroringEntities();

    InputStream openModFile(String file) throws IOException;

    Map<String, List<String>> subclassIndex();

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

    void onLoad(net.minecraft.world.level.block.entity.BlockEntity block);

    float stepHeight(net.minecraft.world.entity.Mob mob);

    boolean isAddedToWorld(Entity entity);

    boolean isMultipartEntity(Entity entity);

    /** True if Level.getEntities returns this entity's parts (Forge: isMultipartEntity; Fabric: EnderDragon only). */
    default boolean partsInEntitySearch(Entity entity) {
        return isMultipartEntity(entity);
    }

    /** True if an internal class name belongs to another loader copy of rustcore in a multi-loader jar. */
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

        private static Platform find() {
            for (String name : new String[] {"rustcore.loader.forge.ForgePlatform", "rustcore.loader.fabric.FabricPlatform"}) {
                try {
                    return (Platform) Class.forName(name, true, Platform.class.getClassLoader()).getDeclaredConstructor().newInstance();
                } catch (ClassNotFoundException e) {
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("ruby: cannot start " + name, e);
                }
            }
            throw new IllegalStateException("ruby: no loader platform in this jar");
        }
    }
}
