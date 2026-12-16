package rustcore;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Reads code of mods and finds reasons why it must not run on several threads at once: it keeps something outside of its own
 * variables, or looks past the chunk it was given. What it cannot follow counts as a reason too.
 */
final class Scan {
    private static final int MOST = 400;
    private static final Map<String, String> DONE = new HashMap<>();

    private static Map<String, List<String>> below;

    private final Map<String, ClassNode> classes = new HashMap<>();
    private int steps;
    private final Set<String> seen = new HashSet<>();
    private final ArrayDeque<String[]> open = new ArrayDeque<>();

    private Scan() {}

    /** The first reason against running the methods of a class at once, or null. `name` has dots. */
    static synchronized String problem(String name) {
        return DONE.computeIfAbsent(name, n -> {
            String problem;
            try {
                problem = new Scan().run(n.replace('.', '/'));
            } catch (Exception | LinkageError e) {
                problem = "unreadable: " + e;
            }
            RustCore.LOG.info("[ruby] {} {}", n, problem == null ? "may run at once" : "runs one at a time: " + problem);
            return problem == null ? "" : problem;
        }).isEmpty() ? null : DONE.get(name);
    }

    private static boolean known(String owner) {
        return owner.startsWith("[") || owner.startsWith("java/") || owner.startsWith("net/minecraft/") || owner.startsWith("net/minecraftforge/") || owner.startsWith("com/mojang/")
            || owner.startsWith("it/unimi/dsi/fastutil/") || owner.startsWith("com/google/common/") || owner.startsWith("org/spongepowered/") || owner.startsWith("com/llamalad7/mixinextras/")
            || owner.startsWith("org/apache/commons/lang3/") || owner.startsWith("org/joml/") || owner.startsWith("org/jetbrains/") || owner.startsWith("org/slf4j/") || owner.startsWith("org/apache/logging/");
    }

    private ClassNode read(String name) throws Exception {
        ClassNode node = classes.get(name);
        if (node != null) return node;
        try (InputStream in = open(name + ".class")) {
            node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        classes.put(name, node);
        return node;
    }

    /** The file as the mod ships it. Classes of mixins cannot be loaded. */
    private static InputStream open(String file) throws IOException {
        InputStream in = Scan.class.getClassLoader().getResourceAsStream(file);
        if (in != null) return in;
        return Platform.get().openModFile(file);
    }

    private String run(String first) throws Exception {
        for (String name = first; !known(name); name = read(name).superName) {
            for (MethodNode m : read(name).methods) if (!m.name.startsWith("<")) open.add(new String[] {name, m.name, m.desc});
        }
        while (!open.isEmpty()) {
            String[] next = open.poll();
            if (!seen.add(String.join(" ", next))) continue;
            if (++steps > MOST) return "too much code";
            String problem = method(next[0], next[1], next[2]);
            if (problem != null) return problem + " in " + next[0].replace('/', '.') + "." + next[1];
        }
        return null;
    }

    private String method(String owner, String name, String desc) throws Exception {
        boolean unknown = (read(owner).access & Opcodes.ACC_INTERFACE) != 0;
        if (unknown && ofChunks(owner)) return null;
        for (String at = owner; !known(at); at = read(at).superName) {
            for (MethodNode m : read(at).methods) {
                if (!m.name.equals(name) || !m.desc.equals(desc)) continue;
                if ((m.access & Opcodes.ACC_ABSTRACT) == 0) {
                    if ((m.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) == 0 && !name.startsWith("<")) below(owner, name, desc);
                    return body(at, m);
                }
                // Parts of the original that a mixin names are those of the original.
                if (m.visibleAnnotations != null && m.visibleAnnotations.stream().anyMatch(a -> a.desc.startsWith("Lorg/spongepowered/"))) return null;
                unknown = true;
            }
        }
        // Otherwise it is inherited from original code.
        return unknown && !below(owner, name, desc) ? "unknown class behind " + name : null;
    }

    /** Follows a method into every class of every mod that may be behind it. Returns whether there is one. */
    private boolean below(String owner, String name, String desc) throws Exception {
        boolean found = false;
        for (String type : index().getOrDefault(owner, List.of())) {
            found = true;
            if (!seen.add("below " + type + " " + name + desc)) continue;
            for (MethodNode m : read(type).methods) if (m.name.equals(name) && m.desc.equals(desc) && (m.access & Opcodes.ACC_ABSTRACT) == 0) open.add(new String[] {type, name, desc});
            below(type, name, desc);
        }
        return found;
    }

    /** The classes directly below each class and interface, as the loader found them when it started (Forge: its scan data). */
    private static Map<String, List<String>> index() {
        if (below != null) return below;
        below = Platform.get().subclassIndex();
        return below;
    }

    private String body(String owner, MethodNode m) {
        if ((m.access & Opcodes.ACC_NATIVE) != 0) return "native code";
        boolean starts = m.name.equals("<init>"), keeps = false, changes = false, writesArray = false, keepsArray = false;
        String kept = "", change = "";
        for (AbstractInsnNode i : m.instructions) {
            int op = i.getOpcode();
            if (op == Opcodes.PUTSTATIC) return "writes " + ((FieldInsnNode) i).name;
            if (op >= Opcodes.IASTORE && op <= Opcodes.SASTORE) writesArray = true;
            if (i instanceof FieldInsnNode f) {
                if (op == Opcodes.PUTFIELD && !(starts && f.owner.equals(owner))) return "writes " + f.name;
                if (op == Opcodes.PUTFIELD) continue;
                if (f.desc.startsWith("[")) keepsArray = true;
                if (f.desc.contains("Random")) return "shared random " + f.name;
                if (f.desc.contains("MutableBlockPos") || f.desc.contains("java/lang/StringBuilder") || f.desc.contains("/mutable/Mutable")) return "shared " + f.name;
                // Configuration, registries and the like are only read. Collections count if the method also changes one.
                if (f.desc.startsWith("Ljava/util/") && !f.desc.startsWith("Ljava/util/concurrent/") && !f.desc.startsWith("Ljava/util/function/") || f.desc.startsWith("Lit/unimi/") || f.desc.startsWith("Lcom/google/common/")) {
                    keeps = true;
                    kept = f.name;
                }
            } else if (i instanceof MethodInsnNode c) {
                if (c.owner.startsWith("java/lang/reflect/") || c.owner.startsWith("java/lang/invoke/")) return "reflection";
                if (c.owner.startsWith("net/minecraft/") && Platform.get().worldClass(c.owner)) return "uses the world";
                if ((c.owner.startsWith("java/util/") && !c.owner.startsWith("java/util/concurrent/") && !c.owner.startsWith("java/util/stream/") || c.owner.startsWith("it/unimi/")) && changes(c.name)) {
                    changes = true;
                    change = c.name;
                }
                if (!known(c.owner)) open.add(new String[] {c.owner, c.name, c.desc});
            } else if (i instanceof InvokeDynamicInsnNode d) {
                for (Object a : d.bsmArgs) if (a instanceof Handle h && !known(h.getOwner())) open.add(new String[] {h.getOwner(), h.getName(), h.getDesc()});
            }
        }
        if (keeps && changes) return change + " while it reads " + kept;
        return writesArray && keepsArray ? "writes to an array it may share" : null;
    }

    /** Whether a mixin has put this interface on chunks. What it keeps then belongs to the chunk, which only one thread works on. */
    private static boolean ofChunks(String owner) throws ClassNotFoundException {
        return Class.forName(owner.replace('/', '.'), false, Scan.class.getClassLoader()).isAssignableFrom(ProtoChunk.class);
    }

    private static boolean changes(String name) {
        for (String start : new String[] {"put", "add", "remove", "clear", "set", "compute", "merge", "push", "pop", "poll", "offer", "replace", "retain", "sort", "insert", "enqueue", "dequeue"}) if (name.startsWith(start)) return true;
        return false;
    }
}
