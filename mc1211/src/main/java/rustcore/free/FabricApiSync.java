package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Free mode with Fabric API: the few places where Fabric API keeps state that two region threads can change at once get the
 * ACC_SYNCHRONIZED flag on the methods that touch it. The mixins of rustcore.mixin.free.fabric.api
 * have no members: they only bring their target to the mixin plugin, which calls {@link #apply} after the class is built. The methods
 * keep their code, so they do the same work as before, one thread at a time; the monitor is the object that owns the state (the
 * instance for an instance method, the class for a static one). The scanner counts these roots as Free only when every method that
 * touches them beside the regions is one of these.
 */
public final class FabricApiSync {
    /** The Fabric API module that adds the methods, and the method names (every overload of each gets the flag). */
    record Spec(String module, List<String> methods) {}

    static final Map<String, Spec> SPECS = Map.of(
        "SyncFuelMixin", new Spec("fabric-content-registries-v0", List.of("getFuelTimes", "resetCache")),
        "SyncFlammableMixin", new Spec("fabric-content-registries-v0", List.of("getEntryMap")),
        "SyncInventoryStorageMixin", new Spec("fabric-transfer-api-v1", List.of("of")),
        "SyncComposterMixin", new Spec("fabric-transfer-api-v1", List.of("get")),
        "SyncCauldronMixin", new Spec("fabric-transfer-api-v1", List.of("get")),
        // merged into ServerLevel by Fabric's lookup ServerWorldMixin (priority 1000); this mixin has 1100, so it comes after
        "SyncLookupCacheMixin", new Spec("fabric-api-lookup-api-v1", List.of("fabric_registerCache", "fabric_invalidateCache")),
        // merged into Level (and BlockEntity, Entity, ChunkAccess, which keep them as they are) by AttachmentTargetsMixin
        "SyncLevelAttachmentsMixin", new Spec("fabric-data-attachment-api-v1", List.of("getAttached", "setAttached", "hasAttached",
            "fabric_writeAttachmentsToNbt", "fabric_readAttachmentsFromNbt", "fabric_hasPersistentAttachments", "fabric_getAttachments")));

    private FabricApiSync() {}

    /** The module of a sync mixin, or null for another mixin. */
    public static String module(String mixin) {
        Spec s = SPECS.get(mixin.substring(mixin.lastIndexOf('.') + 1));
        return s == null ? null : s.module;
    }

    /**
     * Sets ACC_SYNCHRONIZED on the methods of the spec in node. Returns null when every name was found, "" when none was (the module
     * is absent: the caller decides by the mod list), or the names that are missing.
     */
    public static String apply(String mixin, ClassNode node) {
        Spec s = SPECS.get(mixin.substring(mixin.lastIndexOf('.') + 1));
        if (s == null) return null;
        List<String> missing = new ArrayList<>();
        for (String name : s.methods) {
            boolean found = false;
            for (MethodNode m : node.methods) {
                if (!m.name.equals(name) || (m.access & Opcodes.ACC_ABSTRACT) != 0) continue;
                m.access |= Opcodes.ACC_SYNCHRONIZED;
                found = true;
            }
            if (!found) missing.add(name);
        }
        if (missing.isEmpty()) return null;
        return missing.size() == s.methods.size() ? "" : "methods not found: " + String.join(", ", missing);
    }
}
