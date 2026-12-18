package rustcore.free;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Keeps ServerCore's ice/snow counter per region during region ticks: one local reset draw, then one increment per chunk.
 * Keep the original field outside region ticks; apply only to ServerCore's merged accesses in free mode. */
public final class IceAndSnowRewrite {
    private IceAndSnowRewrite() {}

    static final boolean ON = !FreeSwitches.OFF.equals(FreeSwitches.mode("ruby.free.iceAndSnow", false));
    /** ChunkTickCompat's internal name, from this class's own (the Fabric copy is moved to another package). */
    private static final String OWNER = IceAndSnowRewrite.class.getName().replace('.', '/').replace("IceAndSnowRewrite", "ChunkTickCompat");

    /** Number of field accesses wrapped in the last call (for the log of the caller). */
    public static int rewrite(ClassNode node) {
        if (!ON) return 0;
        int n = 0;
        for (MethodNode m : node.methods) {
            if (m.name.equals("<init>") || m.instructions == null) continue;
            int here = 0;
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
                if (!(i instanceof FieldInsnNode f) || !f.owner.equals(node.name) || !f.desc.equals("I") || !f.name.contains("currentIceAndSnowTick")) continue;
                if (f.getOpcode() == Opcodes.GETFIELD) {
                    // level -> level level -> level value -> value
                    InsnList before = new InsnList();
                    before.add(new InsnNode(Opcodes.DUP));
                    m.instructions.insertBefore(f, before);
                    m.instructions.insert(f, new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "iceGet", "(Ljava/lang/Object;I)I", false));
                    here++;
                } else if (f.getOpcode() == Opcodes.PUTFIELD) {
                    // level value -> level value level value -> level value -> (field written)
                    InsnList before = new InsnList();
                    before.add(new InsnNode(Opcodes.DUP2));
                    before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "iceTake", "(Ljava/lang/Object;I)V", false));
                    m.instructions.insertBefore(f, before);
                    here++;
                }
            }
            if (here > 0) {
                m.maxStack += 2;
                n += here;
            }
        }
        return n;
    }
}
