package rustcore.free;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/** Adds ACC_SYNCHRONIZED to shared-state Fabric API methods touched by multiple region threads.
 * Marker mixins in rustcore.mixin.free.fabric.api bring targets to the mixin plugin, which calls apply(). */
public final class FabricApiSync {
    record Spec(String module, List<String> methods) {}

    static final Map<String, Spec> SPECS = Map.of(
        "SyncFuelMixin", new Spec("fabric-content-registries-v0", List.of("getFuelTimes", "resetCache")),
        "SyncFlammableMixin", new Spec("fabric-content-registries-v0", List.of("getEntryMap")),
        "SyncInventoryStorageMixin", new Spec("fabric-transfer-api-v1", List.of("of")),
        "SyncComposterMixin", new Spec("fabric-transfer-api-v1", List.of("get")),
        "SyncCauldronMixin", new Spec("fabric-transfer-api-v1", List.of("get")),
        "SyncLookupCacheMixin", new Spec("fabric-api-lookup-api-v1", List.of("fabric_registerCache", "fabric_invalidateCache")),
        "SyncLevelAttachmentsMixin", new Spec("fabric-data-attachment-api-v1", List.of("getAttached", "setAttached", "hasAttached",
            "fabric_writeAttachmentsToNbt", "fabric_readAttachmentsFromNbt", "fabric_hasPersistentAttachments", "fabric_getAttachments")));

    private FabricApiSync() {}

    public static String module(String mixin) {
        Spec s = SPECS.get(mixin.substring(mixin.lastIndexOf('.') + 1));
        return s == null ? null : s.module;
    }

    /** Sets ACC_SYNCHRONIZED on all non-abstract overloads listed for the mixin.
     * Returns null if all found, "" if none found (module absent), or a message listing missing methods. */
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
