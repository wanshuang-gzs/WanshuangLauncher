package com.wanshuang.launcher;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Android 兼容补丁：The Impossible Library (TIL 0.4.7) 在 Java 17 上会通过 burningwave 的
 * NativeDriver/HybridDriver 初始化反射工具，而这两者最终都会调用 NativeExecutor，
 * 加载 jar 内自带的 glibc 原生库 libNativeExecutor-aarch64.so（依赖 libc.so.6 / GLIBC_2.17 /
 * libstdc++），在 Android(bionic) 上无法加载，导致 Forge 模组扫描阶段直接崩溃：
 *   ObjectProvider$BuildingException ... ConsulterSupplyFunction$Native/Hybrid
 * 实际上 burningwave 自带纯 Java 的 io.github.toolfactory.jvm.DefaultDriver，
 * 完全不依赖原生库。这里改写 TIL 的 Hacks.class 常量池，把驱动类从
 *   org.burningwave.jvm.NativeDriver / HybridDriver
 * 改为
 *   io.github.toolfactory.jvm.DefaultDriver
 * 原 jar 备份为 *.wslorig，可重复执行（已打补丁则跳过）。
 */
final class TilPatch {

    private static final String HACKS_ENTRY = "mods/thecomputerizer/theimpossiblelibrary/api/core/Hacks.class";
    private static final String GFV_ENTRY = "io/github/toolfactory/jvm/function/catalog/GetFieldValueFunction$ForJava7.class";
    private static final String GFV_ASSET = "wsl-til/GetFieldValueFunction_ForJava7.class";
    private static final String OLD_PKG = "org.burningwave.jvm.";
    private static final String NEW_PKG = "io.github.toolfactory.jvm.";
    private static final String OLD_DRIVER1 = "Native";
    private static final String OLD_DRIVER2 = "Hybrid";
    private static final String NEW_DRIVER = "Default";

    /** 仅测试用：JVM 单元测试没有 Android Context，可注入预置的补丁类字节 */
    static byte[] gfvOverride;

    private TilPatch() {}

    static void applyToInstance(File instanceDir) {
        if (instanceDir == null) return;
        File mods = new File(instanceDir, "mods");
        File[] list = mods.listFiles();
        if (list == null) return;
        for (File f : list) {
            String n = f.getName().toLowerCase();
            if (!f.isFile() || !n.startsWith("theimpossiblelibrary-") || !n.endsWith(".jar")) continue;
            try {
                if (apply(f)) Core.log("TIL 兼容补丁已应用（改用纯 Java DefaultDriver）: " + f.getName());
            } catch (Throwable t) {
                Core.log("TIL 兼容补丁跳过: " + t);
            }
        }
    }

    static boolean apply(File jar) throws IOException {
        ZipFile zf = new ZipFile(jar);
        try {
            ZipEntry he = zf.getEntry(HACKS_ENTRY);
            if (he == null) return false;
            byte[] cls = readAll(zf.getInputStream(he));
            byte[] patchedHacks = patchClass(cls);

            byte[] patchedGfv = null;
            ZipEntry ge = zf.getEntry(GFV_ENTRY);
            if (ge != null) {
                byte[] gcls = readAll(zf.getInputStream(ge));
                if (!contains(gcls, "applyUnsafe")) {
                    byte[] gfv = gfvBytes();
                    if (gfv != null && gfv.length > 100 && (gfv[0] & 0xff) == 0xCA && (gfv[1] & 0xff) == 0xFE) {
                        patchedGfv = gfv;
                    }
                }
            }
            if (patchedHacks == null && patchedGfv == null) return false;

            File dir = jar.getParentFile();
            File tmp = new File(dir, jar.getName() + ".wslpatch.tmp");
            ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)));
            try {
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    ZipEntry ne = new ZipEntry(e.getName());
                    if (e.getTime() > 0) ne.setTime(e.getTime());
                    zos.putNextEntry(ne);
                    if (e.getName().equals(HACKS_ENTRY) && patchedHacks != null) {
                        zos.write(patchedHacks);
                    } else if (e.getName().equals(GFV_ENTRY) && patchedGfv != null) {
                        zos.write(patchedGfv);
                    } else if (!e.isDirectory()) {
                        InputStream in = zf.getInputStream(e);
                        try {
                            copy(in, zos);
                        } finally {
                            in.close();
                        }
                    }
                    zos.closeEntry();
                }
            } finally {
                zos.close();
            }
            File bak = new File(dir, jar.getName() + ".wslorig");
            if (!bak.exists()) copyFile(jar, bak);
            if (!jar.delete() || !tmp.renameTo(jar)) {
                copyFile(tmp, jar);
                tmp.delete();
            }
            return true;
        } finally {
            try {
                zf.close();
            } catch (Throwable ignored) {}
        }
    }

    private static byte[] gfvBytes() {
        if (gfvOverride != null) return gfvOverride;
        if (Core.ctx == null) return null;
        try {
            InputStream in = Core.ctx.getAssets().open(GFV_ASSET);
            try {
                return readAll(in);
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            Core.log("读取 TIL 字段补丁资源失败: " + t);
            return null;
        }
    }

    private static boolean contains(byte[] data, String ascii) {
        byte[] pat = ascii.getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i <= data.length - pat.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (data[i + j] != pat[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    /**
     * 只改写常量池中的 3 个 UTF8 字符串（所有引用都是常量池下标，重排长度不影响其余字节）：
     *   "org.burningwave.jvm." -> "io.github.toolfactory.jvm."
     *   "Native" / "Hybrid"   -> "Default"
     * 返回 null 表示无需修改（不是 TIL 的 Hacks 类或已经打过补丁）。
     */
    private static byte[] patchClass(byte[] cls) {
        if (cls == null || cls.length < 12) return null;
        if ((cls[0] & 0xff) != 0xCA || (cls[1] & 0xff) != 0xFE || (cls[2] & 0xff) != 0xBA || (cls[3] & 0xff) != 0xBE) return null;
        int cpCount = u2(cls, 8);
        if (cpCount <= 0) return null;
        ByteArrayOutputStream cpOut = new ByteArrayOutputStream(cls.length + 64);
        writeU2(cpOut, cpCount);
        int off = 10;
        boolean changed = false;
        boolean pkgReplaced = false;
        try {
            for (int i = 1; i < cpCount; i++) {
                if (off >= cls.length) return null;
                int tag = cls[off] & 0xff;
                switch (tag) {
                    case 1: {
                        int len = u2(cls, off + 1);
                        if (off + 3 + len > cls.length) return null;
                        String s = new String(cls, off + 3, len, StandardCharsets.UTF_8);
                        String ns = s;
                        if (s.equals(OLD_PKG)) {
                            ns = NEW_PKG;
                            pkgReplaced = true;
                        } else if (s.equals(OLD_DRIVER1) || s.equals(OLD_DRIVER2)) {
                            ns = NEW_DRIVER;
                        }
                        if (!ns.equals(s)) {
                            changed = true;
                            byte[] nb = ns.getBytes(StandardCharsets.UTF_8);
                            cpOut.write(1);
                            writeU2(cpOut, nb.length);
                            cpOut.write(nb);
                        } else {
                            cpOut.write(1);
                            cpOut.write(cls, off + 1, 2);
                            cpOut.write(cls, off + 3, len);
                        }
                        off += 3 + len;
                        break;
                    }
                    case 7:
                    case 8:
                    case 16:
                    case 19:
                    case 20:
                        cpOut.write(tag);
                        cpOut.write(cls, off + 1, 2);
                        off += 3;
                        break;
                    case 15:
                        cpOut.write(tag);
                        cpOut.write(cls, off + 1, 3);
                        off += 4;
                        break;
                    case 3:
                    case 4:
                    case 9:
                    case 10:
                    case 11:
                    case 12:
                    case 17:
                    case 18:
                        cpOut.write(tag);
                        cpOut.write(cls, off + 1, 4);
                        off += 5;
                        break;
                    case 5:
                    case 6:
                        cpOut.write(tag);
                        cpOut.write(cls, off + 1, 8);
                        off += 9;
                        i++;
                        break;
                    default:
                        return null;
                }
            }
        } catch (IOException e) {
            return null;
        }
        // 必须确实替换了包名才是有效的 TIL 驱动补丁
        if (!changed || !pkgReplaced) return null;
        byte[] cp = cpOut.toByteArray();
        int rest = cls.length - off;
        byte[] out = new byte[8 + cp.length + rest];
        System.arraycopy(cls, 0, out, 0, 8);
        System.arraycopy(cp, 0, out, 8, cp.length);
        System.arraycopy(cls, off, out, 8 + cp.length, rest);
        return out;
    }

    private static int u2(byte[] d, int off) {
        return ((d[off] & 0xff) << 8) | (d[off + 1] & 0xff);
    }

    private static void writeU2(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            copy(in, bos);
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void copy(InputStream in, java.io.OutputStream out) throws IOException {
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static void copyFile(File src, File dst) throws IOException {
        InputStream in = new java.io.FileInputStream(src);
        try {
            java.io.OutputStream out = new FileOutputStream(dst);
            try {
                copy(in, out);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }
}
