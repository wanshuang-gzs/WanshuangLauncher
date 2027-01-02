import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 给 lwjgl-glfw-classes.jar 里 org.lwjgl.glfw.GLFW.glfwSwapBuffers(J)V 方法开头插入
 *   invokestatic wsl/hook/FpsHook.onFrame()V
 * 并把 FpsHook.class 一起打进 jar。
 *
 * 用法: java -cp "asm.jar;." PatchGlfwJar <原jar> <输出jar> <FpsHook.class>
 */
public final class PatchGlfwJar {
    private static final String TARGET = "org/lwjgl/glfw/GLFW.class";
    private static final String HOOK_ENTRY = "wsl/hook/FpsHook.class";

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: PatchGlfwJar <in.jar> <out.jar> <FpsHook.class>");
            System.exit(2);
        }
        File in = new File(args[0]);
        File out = new File(args[1]);
        byte[] hookClass = Files.readAllBytes(new File(args[2]).toPath());
        byte[] patchedGlfw = null;
        File tmp = new File(out.getAbsolutePath() + ".tmp");
        if (tmp.exists()) tmp.delete();

        try (ZipInputStream zin = new ZipInputStream(new FileInputStream(in));
             ZipOutputStream zout = new ZipOutputStream(new FileOutputStream(tmp))) {
            ZipEntry e;
            boolean injected = false;
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                // 改动过的 jar 旧索引、签名文件不能留
                if (name.equals("META-INF/INDEX.LIST") || name.endsWith(".SF") || name.endsWith(".RSA")
                        || name.endsWith(".DSA")) {
                    continue;
                }
                byte[] data = readAll(zin);
                if (TARGET.equals(name)) {
                    data = patchGlfw(data);
                    patchedGlfw = data;
                }
                if (name.equals("META-INF/MANIFEST.MF")) {
                    // 稍后统一重新写一份干净的 Manifest（保留原有内容）
                    writeEntry(zout, name, data);
                    continue;
                }
                if (HOOK_ENTRY.equals(name)) continue; // 用新编译的覆盖
                writeEntry(zout, name, data);
            }
            if (patchedGlfw == null) throw new IllegalStateException("GLFW.class not found in " + in);
            writeEntry(zout, HOOK_ENTRY, hookClass);
            injected = true;
            System.out.println("patched: " + TARGET + ", hook=" + HOOK_ENTRY + " size=" + hookClass.length
                    + ", injected=" + injected);
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) {
            Files.copy(tmp.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmp.delete();
        }
    }

    private static byte[] patchGlfw(byte[] original) {
        ClassReader cr = new ClassReader(original);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                                             String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                if ("glfwSwapBuffers".equals(name) && "(J)V".equals(desc)) {
                    final MethodVisitor base = mv;
                    return new MethodVisitor(Opcodes.ASM9, base) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            base.visitMethodInsn(Opcodes.INVOKESTATIC, "wsl/hook/FpsHook", "onFrame", "()V", false);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }

    private static void writeEntry(ZipOutputStream zout, String name, byte[] data) throws Exception {
        ZipEntry ne = new ZipEntry(name);
        zout.putNextEntry(ne);
        zout.write(data);
        zout.closeEntry();
    }

    private static byte[] readAll(InputStream zin) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = zin.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
