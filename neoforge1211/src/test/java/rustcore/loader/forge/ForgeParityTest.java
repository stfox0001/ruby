package rustcore.loader.forge;


import java.util.Map;
import net.minecraft.core.HolderLookup;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.neoforged.neoforge.common.world.chunk.ForcedChunkManager;

/** Check platform decisions against unmodified NeoForge classes. */
public final class ForgeParityTest {
    public static void main(String[] args) throws ReflectiveOperationException {
        ForgePlatform platform = new ForgePlatform();
        check(platform.forcingTicket(TicketType.FORCED), "vanilla forced ticket");
        check(!platform.forcingTicket(TicketType.PLAYER), "player ticket");
        for (String name : new String[]{"BLOCK", "BLOCK_TICKING", "ENTITY", "ENTITY_TICKING"}) {
            var ticket = ForcedChunkManager.class.getDeclaredField(name);
            ticket.setAccessible(true);
            check(platform.forcingTicket((TicketType<?>) ticket.get(null)), name);
        }
        check(!platform.forcingTicket(TicketType.create("neoforge:other", Integer::compare)), "other ticket");
        var join = PersistentEntitySectionManager.class.getDeclaredMethod("addEntityWithoutEvent", EntityAccess.class, boolean.class);
        check(join.getReturnType() == boolean.class, "entity join method signature");

        // NeoForge caches missing files as an empty Optional, just like vanilla.
        DimensionDataStorage storage = new DimensionDataStorage(java.nio.file.Path.of("parity-empty"), null, (HolderLookup.Provider) null);
        var field = DimensionDataStorage.class.getDeclaredField("cache");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, java.util.Optional<SavedData>> cache = (Map<String, java.util.Optional<SavedData>>) field.get(storage);
        String key = "missing";
        SavedData.Factory<SavedData> factory = new SavedData.Factory<>(() -> null, (tag, registries) -> null);
        check(!platform.savedDataReadOnly(cache, key), "not loaded yet");
        check(storage.get(factory, key) == null, "missing file returns null");
        check(cache.containsKey(key) && cache.get(key).isEmpty() && platform.savedDataReadOnly(cache, key), "cached null is read-only");
        check(storage.get(factory, key) == null && cache.get(key).isEmpty(), "missing file still returns null");
        System.out.println("NeoForge cache, entity join and forced ticket checks passed");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
