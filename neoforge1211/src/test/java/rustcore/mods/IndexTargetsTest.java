package rustcore.mods;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import static org.objectweb.asm.Opcodes.*;

/** Offline structure fixtures: no game or optional mod classes are loaded. */
public final class IndexTargetsTest {
    private static final String TRAINS = "com/simibubi/create/content/trains/";
    private static final String SYNC = TRAINS + "graph/TrackGraphSync";
    private static final String MANAGER = TRAINS + "GlobalRailwayManager";
    private static final String LIST = "Ljava/util/List;";

    public static void main(String[] args) {
        verify(true, false, true, 0, "matching packet group");
        verify(false, false, false, 1, "missing shadow field");
        verify(true, true, false, 1, "extra clear call");
        List<String> messages = new ArrayList<>();
        check(!IndexTargets.check(IndexTargets.Group.PACKETS, n -> null, messages::add) && messages.isEmpty(), "absent is silent");
        check(!IndexTargets.check(IndexTargets.Group.PACKETS,
                n -> n.equals("com/simibubi/create/Create") ? new ByteArrayInputStream(new byte[0]) : null,
                messages::add) && messages.size() == 1, "installed with renamed target");
        System.out.println("ALL PASSED");
    }

    private static void verify(boolean field, boolean duplicate, boolean expected, int warnings, String name) {
        Map<String, byte[]> classes = new HashMap<>();
        classes.put(SYNC, sync(field, duplicate));
        classes.put(MANAGER, manager());
        List<String> messages = new ArrayList<>();
        boolean ok = IndexTargets.check(IndexTargets.Group.PACKETS,
                n -> classes.containsKey(n) ? new ByteArrayInputStream(classes.get(n)) : null, messages::add);
        check(ok == expected && messages.size() == warnings, name + " " + messages);
    }

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }

    private static ClassWriter type(String name) {
        ClassWriter out = new ClassWriter(0);
        out.visit(V21, ACC_PUBLIC, name, null, "java/lang/Object", null);
        return out;
    }

    private static MethodVisitor method(ClassWriter out, int access, String name, String desc) {
        MethodVisitor m = out.visitMethod(access, name, desc, null, null);
        m.visitCode();
        return m;
    }

    private static void finish(MethodVisitor m, int stack, int locals) {
        m.visitInsn(RETURN);
        m.visitMaxs(stack, locals);
        m.visitEnd();
    }

    private static void queue(MethodVisitor m, String action, String descriptor) {
        m.visitVarInsn(ALOAD, 0);
        m.visitFieldInsn(GETFIELD, SYNC, "queuedPackets", LIST);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/List", action, descriptor, true);
    }

    private static byte[] sync(boolean field, boolean duplicate) {
        ClassWriter w = type(SYNC);
        if (field) w.visitField(0, "queuedPackets", LIST, null, null).visitEnd();
        finish(method(w, ACC_PRIVATE, "flushGraphPacket", "()V"), 0, 1);
        finish(method(w, ACC_PRIVATE, "sendRollCall", "()V"), 0, 1);
        finish(method(w, ACC_PUBLIC, "sendFullGraphTo", "(L" + TRAINS + "graph/TrackGraph;Lnet/minecraft/server/level/ServerPlayer;)V"), 0, 3);
        MethodVisitor m = method(w, ACC_PUBLIC, "serverTick", "()V");
        m.visitVarInsn(ALOAD, 0);
        m.visitMethodInsn(INVOKEVIRTUAL, SYNC, "flushGraphPacket", "()V", false);
        queue(m, "iterator", "()Ljava/util/Iterator;");
        m.visitVarInsn(ASTORE, 1);
        Label test = new Label(), done = new Label();
        m.visitLabel(test);
        m.visitVarInsn(ALOAD, 1);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
        m.visitJumpInsn(IFEQ, done);
        m.visitVarInsn(ALOAD, 1);
        m.visitMethodInsn(INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
        m.visitInsn(POP);
        m.visitJumpInsn(GOTO, test);
        m.visitLabel(done);
        queue(m, "clear", "()V");
        if (duplicate) queue(m, "clear", "()V");
        m.visitVarInsn(ALOAD, 0);
        m.visitMethodInsn(INVOKEVIRTUAL, SYNC, "sendRollCall", "()V", false);
        finish(m, 1, 2);
        w.visitEnd();
        return w.toByteArray();
    }

    private static byte[] manager() {
        ClassWriter w = type(MANAGER);
        w.visitField(ACC_PUBLIC, "sync", "L" + SYNC + ";", null, null).visitEnd();
        MethodVisitor m = method(w, ACC_PUBLIC, "playerLogin", "(Lnet/minecraft/world/entity/player/Player;)V");
        finish(m, 0, 2);
        w.visitEnd();
        return w.toByteArray();
    }

    private IndexTargetsTest() {}
}

