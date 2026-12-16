package rustcore.free;

import java.lang.reflect.Method;
import java.util.concurrent.Executor;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import rustcore.mixin.free.ChunkMapAccess;

/**
 * C2ME's rewritten chunk system replaces the chunk futures of ChunkMap, whose main thread bodies are steps of the chunk's section
 * (ChunkStepsMixin, ChunkFullStepMixin). It gives its own bodies to {@code Schedulers.from(chunkMap.mainThreadExecutor)} instead, so block
 * writes, block entities and tick lists of a chunk getting full went into a region that ticked at the same time. That executor gets
 * {@link Global#wrap} here, as the original futures do: the body, and what RxJava runs at once when it completes, is a step of the section.
 */
public final class C2meSteps {
    private C2meSteps() {}

    private static final org.slf4j.Logger LOG = com.mojang.logging.LogUtils.getLogger();
    private static final String SELF = C2meSteps.class.getName().replace('.', '/');
    private static final String CONTEXT = "com/ishland/c2me/rewrites/chunksystem/common/ChunkLoadingContext";
    private static volatile Method tacs, holder, key;

    /** Number of main thread schedulers wrapped in the class. ReadFromDisk: only the unload; its load makes a chunk no region has yet. */
    public static int rewrite(ClassNode node) {
        int n = 0;
        boolean disk = node.name.endsWith("/ReadFromDisk");
        for (MethodNode m : node.methods) {
            if (m.instructions == null || (m.access & Opcodes.ACC_STATIC) != 0 || !m.desc.startsWith("(L" + CONTEXT + ";")) continue;
            if (disk && !m.name.equals("preDowngradeFromThis")) continue;
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
                if (!(i instanceof MethodInsnNode from) || !from.owner.equals("io/reactivex/rxjava3/schedulers/Schedulers") || !from.name.equals("from")
                        || !from.desc.startsWith("(Ljava/util/concurrent/Executor;)")) continue;
                AbstractInsnNode before = i.getPrevious();
                while (before != null && before.getOpcode() < 0) before = before.getPrevious();
                if (!(before instanceof MethodInsnNode main) || !main.name.equals("getMainThreadExecutor")) continue;
                InsnList add = new InsnList();
                add.add(new VarInsnNode(Opcodes.ALOAD, 1));
                add.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "wrap", "(Ljava/util/concurrent/Executor;Ljava/lang/Object;)Ljava/util/concurrent/Executor;", false));
                m.instructions.insertBefore(i, add);
                n++;
            }
        }
        return n;
    }

    public static void report(String target, int n) {
        String name = target.substring(target.lastIndexOf('.') + 1);
        if (n > 0) LOG.info("[free] C2ME chunk system: {} main thread parts of {} run as steps of their region", n, name);
        else LOG.warn("[free] C2ME chunk system: no main thread part found in {}; its chunk changes are not held to their region", name);
    }

    public static Executor wrap(Executor main, Object context) {
        try {
            if (key == null) {
                Method t = context.getClass().getMethod("tacs"), h = context.getClass().getMethod("holder");
                Method k = h.getReturnType().getMethod("getKey");
                tacs = t;
                holder = h;
                key = k;
            }
            ServerLevel level = ((ChunkMapAccess) (ChunkMap) tacs.invoke(context)).rustcore$level();
            return Global.wrap(level, (ChunkPos) key.invoke(holder.invoke(context)), main);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("[free] C2ME chunk system: unknown ChunkLoadingContext", e);
        }
    }
}
