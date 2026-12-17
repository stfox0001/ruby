package rustcore.loader.forge;


import java.util.Map;
import net.minecraft.core.HolderLookup;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.neoforged.neoforge.common.NeoForgeMod;

/** Check platform decisions against unmodified NeoForge classes. */
public final class ForgeParityTest {
    public static void main(String[] args) throws ReflectiveOperationException {
        // TicketType is now a built-in registry; initialize it before touching any ticket.
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        ForgePlatform platform = new ForgePlatform();
        check(platform.forcingTicket(TicketType.FORCED), "vanilla forced ticket");
        check(!platform.forcingTicket(TicketType.PLAYER_SPAWN), "temporary player spawn");
        check(!platform.forcingTicket(TicketType.SPAWN_SEARCH), "spawn search");
        check(!platform.forcingTicket(TicketType.PLAYER_LOADING), "player loading");
        check(!platform.forcingTicket(TicketType.PLAYER_SIMULATION), "player simulation");
        for (var holder : java.util.List.of(NeoForgeMod.BLOCK_TICKET, NeoForgeMod.ENTITY_TICKET,
                NeoForgeMod.BLOCK_WITH_NATURAL_SPAWNING_TICKET, NeoForgeMod.ENTITY_WITH_NATURAL_SPAWNING_TICKET)) {
            var key = holder.unwrapKey().orElseThrow().location();
            check(ForgePlatform.forcingKey(key), key.toString());
            if (holder.isBound()) check(platform.forcingTicket(holder.value()), key.toString());
        }
        check(!ForgePlatform.forcingKey(net.minecraft.resources.ResourceLocation.parse("neoforge:other")), "other ticket");
        check(!platform.forcingTicket(new TicketType(0L, TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION)),
            "unregistered record is not a forced ticket");
        var join = PersistentEntitySectionManager.class.getDeclaredMethod("addEntityWithoutEvent", EntityAccess.class, boolean.class);
        check(join.getReturnType() == boolean.class, "entity join method signature");

        // NeoForge caches missing files as an empty Optional, just like vanilla.
        DimensionDataStorage storage = new DimensionDataStorage(new SavedData.Context(null, 0L), java.nio.file.Path.of("parity-empty"), null, (HolderLookup.Provider) null);
        var field = DimensionDataStorage.class.getDeclaredField("cache");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<SavedDataType<?>, java.util.Optional<SavedData>> cache = (Map<SavedDataType<?>, java.util.Optional<SavedData>>) field.get(storage);
        var key = new SavedDataType<TicketStorage>("missing", TicketStorage::new, TicketStorage.CODEC, TicketStorage.TYPE.dataFixType());
        check(!platform.savedDataReadOnly(cache, key), "not loaded yet");
        check(storage.get(key) == null, "missing file returns null");
        check(cache.containsKey(key) && cache.get(key).isEmpty() && platform.savedDataReadOnly(cache, key), "cached null is read-only");
        check(storage.get(key) == null && cache.get(key).isEmpty(), "missing file still returns null");
        System.out.println("NeoForge cache, entity join and forced ticket checks passed");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
