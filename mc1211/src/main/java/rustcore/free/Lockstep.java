package rustcore.free;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Item 19: whether the server runs in lockstep (對表), decided once per run when the first level is made (the registries are frozen and the
 * datapack registries loaded by then), and printed as {@code [ruby] lockstep: on/off (reason: ...)}.
 *
 * <ul>
 * <li>{@code -Druby.lockstep=on|off} decides when given.</li>
 * <li>Forge (and NeoForge): never.</li>
 * <li>Fabric with Carpet, or with any mod whose fabric.mod.json requires {@code carpet}: on.</li>
 * <li>Fabric where blocks, items, entity types, block entity types, fluids, enchantments, mob effects, biomes and dimensions all come only
 * from the {@code minecraft} namespace (an optimization-only pack: Lithium, FerriteCore, ...): on.</li>
 * <li>Anything else: off.</li>
 * </ul>
 *
 * <p>In free mode, lockstep runs each level inside its vanilla tick, one level after the other, and each level as one region
 * ({@link #oneRegion}, Land.single): the original level tick is one ordered walk that draws one level random, one sub-tick counter
 * and one entity id counter, and two regions of one level running at the same time interleave those draws differently (a far machine
 * changed the TNT kick of a duper near spawn). The next level cannot start until the current batch and its handoffs finish. All levels
 * share Carpet's tick decision. Default: several regions per level stay parallel (each machine
 * plays as in vanilla; only the order of random draws between far-apart regions differs). {@code -Druby.lockstep.oneRegion=on} keeps all
 * land of a level in one region for exact vanilla order, at the cost of parallel ticking inside a level.
 * Off keeps independent region clocks.
 */
public final class Lockstep {
    private static final Logger LOG = LoggerFactory.getLogger("ruby");
    private static volatile MinecraftServer decidedFor;
    private static volatile boolean on;
    private static volatile String reason;

    private Lockstep() {}

    /** Decides once for this server (Server thread, the first level made or the first tick). */
    public static synchronized void decide(MinecraftServer server) {
        if (decidedFor == server) return;
        String why;
        boolean v;
        String prop = System.getProperty(rustcore.RubyProperties.key("ruby.lockstep"));
        prop = prop == null ? "" : prop.trim().toLowerCase(Locale.ROOT);
        if (prop.equals("on") || prop.equals("off")) {
            v = prop.equals("on");
            why = "-Druby.lockstep=" + prop;
        } else {
            rustcore.Platform pf = rustcore.Platform.get();
            if (!"fabric".equals(pf.name())) {
                v = false;
                why = "Forge/NeoForge never runs in lockstep";
            } else if (pf.modIds().contains("carpet")) {
                v = true;
                why = "Carpet is installed";
            } else {
                Collection<String> needCarpet = pf.modsDependingOn("carpet");
                if (!needCarpet.isEmpty()) {
                    v = true;
                    why = "mods that require carpet: " + String.join(", ", needCarpet);
                } else {
                    List<String> foreign = foreignContent(server);
                    v = foreign.isEmpty();
                    why = v ? "Fabric with only minecraft content (blocks, items, entity types, block entity types, fluids, enchantments, "
                        + "mob effects, biomes, dimensions): an optimization-only pack" : "Fabric with mod content: " + String.join(", ", foreign);
                }
            }
        }
        on = v;
        reason = why;
        decidedFor = server;
        LOG.info("[ruby] lockstep: {} (reason: {})", v ? "on" : "off", why);
        if (v && ONE_REGION) LOG.info("[ruby] lockstep: one region per level (-Druby.lockstep.oneRegion=on): exact vanilla order, no parallel ticking inside a level");
    }

    /** -Druby.lockstep.oneRegion=on: all land of a level in one region (exact vanilla order, no parallel regions). Off by default. */
    private static final boolean ONE_REGION = "on".equalsIgnoreCase(System.getProperty(rustcore.RubyProperties.key("ruby.lockstep.oneRegion"), "off").trim());

    /** Lockstep with all land of a level in one region (Land.single), read when a level gets its regions. */
    public static boolean oneRegion() {
        return on && ONE_REGION;
    }

    /** Lockstep is on for the server decided last. */
    public static boolean on() {
        return on;
    }

    public static String reason() {
        return reason;
    }

    /** "registry: namespaces" for every checked registry that holds anything outside minecraft; empty when none does. */
    static List<String> foreignContent(MinecraftServer server) {
        List<String> out = new ArrayList<>();
        check(out, "blocks", BuiltInRegistries.BLOCK);
        check(out, "items", BuiltInRegistries.ITEM);
        check(out, "entity types", BuiltInRegistries.ENTITY_TYPE);
        check(out, "block entity types", BuiltInRegistries.BLOCK_ENTITY_TYPE);
        check(out, "fluids", BuiltInRegistries.FLUID);
        check(out, "mob effects", BuiltInRegistries.MOB_EFFECT);
        try {
            check(out, "enchantments", server.registryAccess().registryOrThrow(Registries.ENCHANTMENT)); // 1.21: data driven
            check(out, "biomes", server.registryAccess().registryOrThrow(Registries.BIOME));
            check(out, "dimensions", server.registryAccess().registryOrThrow(Registries.LEVEL_STEM));
        } catch (RuntimeException e) {
            out.add("biomes/dimensions unreadable (" + e + ")");
        }
        return out;
    }

    private static void check(List<String> out, String what, Registry<?> reg) {
        TreeSet<String> ns = new TreeSet<>();
        for (ResourceLocation k : reg.keySet()) if (!"minecraft".equals(k.getNamespace())) ns.add(k.getNamespace());
        if (ns.isEmpty()) return;
        List<String> first = new ArrayList<>(ns);
        String list = first.size() > 5 ? String.join(" ", first.subList(0, 5)) + " +" + (first.size() - 5) : String.join(" ", first);
        out.add(what + " (" + list + ")");
    }
}
