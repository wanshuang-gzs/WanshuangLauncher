package com.wanshuang.launcher;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 标题界面左下角的版本显示：原版是写死在 TitleScreen 里的字符串拼接 "Minecraft " + 版本号，
 * 这里统一改成「版本/wanshuang launcher」。
 *
 * 客户端 jar 里的类名是混淆名、每版都变，所以按内容定位：找出常量池里恰好等于字符串拼接配方
 * "Minecraft \u0001" 的 class（\u0001 是 javac 生成 makeConcatWithConstants 时留给动态参数的
 * 占位符），把这个 UTF8 常量换成 "\u0001/wanshuang launcher"。常量池条目都是按下标引用的，
 * 只改这一条的内容和长度，其余字节原样保留。
 *
 * 原版客户端 jar 带 Mojang 签名（META-INF/MOJANGCS.SF / .RSA），改动后 JVM 加载时会校验失败，
 * 所以不动原 jar，而是在同目录生成一份去掉签名文件的补丁副本 <版本>.wsl.jar 放到 classpath。
 *
 * 幂等：在原 jar 同目录写 .wsl-brand 记录原 jar 的长度、修改时间和补丁版本；原 jar 被重新
 * 下载或改动后标记失效，会重新生成副本。
 *
 * 另外，补丁副本没有签名，游戏会认为客户端「已修改」并在版本号后面追加一段说明文字
 * （menu.modded）。这里把标题界面里判断「是否已修改」的那次调用直接短路成 false，
 * 画面上就只剩「版本/wanshuang launcher」。
 */
final class TitleBranding {

    private static final String OLD_RECIPE = "Minecraft \u0001";
    private static final String NEW_RECIPE = "\u0001/wanshuang launcher";
    private static final byte[] OLD_BYTES = OLD_RECIPE.getBytes(StandardCharsets.UTF_8);
    private static final byte[] NEW_BYTES = NEW_RECIPE.getBytes(StandardCharsets.UTF_8);
    private static final String MODDED_KEY = "menu.modded";
    private static final byte[] MODDED_BYTES = MODDED_KEY.getBytes(StandardCharsets.UTF_8);
    private static final String PATCHED_SUFFIX = ".wsl.jar";
    private static final String MARKER_SUFFIX = ".wsl-brand";
    /** 补丁逻辑有变化时递增，旧标记会因此失效并重新生成副本。 */
    private static final int PATCH_VERSION = 2;

    private TitleBranding() {}

    /** 返回应放进 classpath 的客户端 jar：打过补丁的副本，或原 jar。 */
    static File patched(File jar, Consumer<String> log) {
        if (jar == null || !jar.isFile()) return jar;
        try {
            File dir = jar.getParentFile();
            String name = jar.getName();
            String base = name.endsWith(".jar") ? name.substring(0, name.length() - 4) : name;
            File copy = new File(dir, base + PATCHED_SUFFIX);
            File marker = new File(dir, name + MARKER_SUFFIX);
            String stamp = jar.length() + ":" + jar.lastModified() + ":" + PATCH_VERSION;

            String mark = marker.isFile() ? readText(marker) : "";
            if (mark.startsWith(stamp + "|")) {
                if (mark.endsWith("|0")) return jar;
                if (copy.isFile()) return copy;
            }

            int n = build(jar, copy);
            writeText(marker, stamp + "|" + (n > 0 ? "1" : "0"));
            if (n > 0) {
                if (log != null) {
                    log.accept("标题界面版本显示已改为「版本/wanshuang launcher」（补丁副本 " + copy.getName() + "）");
                }
                return copy;
            }
            if (copy.isFile()) copy.delete();
            return jar;
        } catch (Throwable t) {
            if (log != null) log.accept("标题界面版本显示补丁跳过: " + t);
            return jar;
        }
    }

    /** 生成补丁副本，返回改写的 class 数量；0 表示无需改动（不会留下副本）。 */
    private static int build(File src, File out) throws IOException {
        ZipFile zf = new ZipFile(src);
        try {
            // 第一遍只扫描：没有需要改的 class 就不生成副本
            boolean need = false;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (!need && en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory() || !e.getName().endsWith(".class")) continue;
                if (patchClass(readAll(zf.getInputStream(e))) != null) need = true;
            }
            if (!need) return 0;

            File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
            ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)));
            int patched = 0;
            try {
                en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (isSignature(e.getName())) continue; // 副本不带签名文件
                    ZipEntry ne = new ZipEntry(e.getName());
                    if (e.getTime() > 0) ne.setTime(e.getTime());
                    if (e.getMethod() == ZipEntry.STORED) {
                        ne.setMethod(ZipEntry.STORED);
                        ne.setSize(e.getSize());
                        ne.setCompressedSize(e.getCompressedSize());
                        ne.setCrc(e.getCrc());
                    }
                    zos.putNextEntry(ne);
                    if (!e.isDirectory()) {
                        if (e.getName().endsWith(".class")) {
                            byte[] cls = readAll(zf.getInputStream(e));
                            byte[] fixed = patchClass(cls);
                            if (fixed != null) {
                                patched++;
                                zos.write(fixed);
                            } else {
                                zos.write(cls);
                            }
                        } else {
                            copy(zf.getInputStream(e), zos);
                        }
                    }
                    zos.closeEntry();
                }
            } finally {
                zos.close();
            }
            if (patched == 0) {
                tmp.delete();
                return 0;
            }
            try {
                Files.move(tmp.toPath(), out.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable t) {
                if (!out.delete() || !tmp.renameTo(out)) {
                    copyFile(tmp, out);
                    tmp.delete();
                }
            }
            return patched;
        } finally {
            try {
                zf.close();
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isSignature(String name) {
        if (name == null) return false;
        String n = name.toUpperCase();
        return n.startsWith("META-INF/")
                && (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC"));
    }

    /**
     * 改写单个 class：常量池里的版本显示配方，以及「已修改」后缀的判断。
     * 返回 null 表示无需修改（没有旧配方、没有后缀判断，或已经打过补丁）。
     * 遇到不认识的结构一律放弃，避免改坏 class。
     */
    private static byte[] patchClass(byte[] cls) {
        if (cls == null || cls.length < 12) return null;
        if ((cls[0] & 0xff) != 0xCA || (cls[1] & 0xff) != 0xFE
                || (cls[2] & 0xff) != 0xBA || (cls[3] & 0xff) != 0xBE) return null;
        if (!contains(cls, OLD_BYTES) && !contains(cls, MODDED_BYTES)) return null;
        int cpCount = u2(cls, 8);
        if (cpCount <= 0) return null;

        // 常量池索引表：改写后的常量池条目位置不变，按下标引用即可
        int[] tags = new int[cpCount];
        int[] a = new int[cpCount];      // 第一个 u2 操作数
        int[] b = new int[cpCount];      // 第二个 u2 操作数
        int[] strOff = new int[cpCount]; // UTF8：字节在原 class 里的偏移
        int[] strLen = new int[cpCount]; // UTF8：字节长度

        ByteArrayOutputStream cpOut = new ByteArrayOutputStream(cls.length + 32);
        writeU2(cpOut, cpCount);
        int off = 10;
        boolean changed = false;
        try {
            for (int i = 1; i < cpCount; i++) {
                if (off >= cls.length) return null;
                int tag = cls[off] & 0xff;
                tags[i] = tag;
                switch (tag) {
                    case 1: {
                        int len = u2(cls, off + 1);
                        if (off + 3 + len > cls.length) return null;
                        a[i] = len;
                        strOff[i] = off + 3;
                        strLen[i] = len;
                        if (len == OLD_BYTES.length && equalsAt(cls, off + 3, OLD_BYTES)) {
                            cpOut.write(1);
                            writeU2(cpOut, NEW_BYTES.length);
                            cpOut.write(NEW_BYTES);
                            changed = true;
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
                        a[i] = u2(cls, off + 1);
                        cpOut.write(tag);
                        cpOut.write(cls, off + 1, 2);
                        off += 3;
                        break;
                    case 15:
                        a[i] = u2(cls, off + 1);
                        b[i] = u2(cls, off + 3);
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
                        a[i] = u2(cls, off + 1);
                        b[i] = u2(cls, off + 3);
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
        byte[] cp = cpOut.toByteArray();
        int rest = cls.length - off;
        byte[] out = new byte[8 + cp.length + rest];
        System.arraycopy(cls, 0, out, 0, 8);
        System.arraycopy(cp, 0, out, 8, cp.length);
        System.arraycopy(cls, off, out, 8 + cp.length, rest);

        int shorted = disableModdedSuffix(out, 8 + cp.length, cls, cpCount, tags, a, b, strOff, strLen);
        if (!changed && shorted == 0) return null;
        return out;
    }

    /**
     * 把「客户端是否已修改」的判断短路成 false。
     *
     * 标题界面里的形状是：invokestatic X:()LY;  invokevirtual Y.a:()Z;  ifeq 跳过;
     * 紧随其后用 ldc_w 引用字符串 "menu.modded"。把 invokevirtual 三个字节换成
     * pop / iconst_0 / nop：长度不变、栈平衡，ifeq 永远成立，后缀文字就不会拼上去。
     * 只在常量池索引全部对得上时才动手，返回改写次数。
     */
    private static int disableModdedSuffix(byte[] out, int from, byte[] cls, int cpCount,
                                           int[] tags, int[] a, int[] b, int[] strOff, int[] strLen) {
        int count = 0;
        for (int p = from; p + 9 <= out.length; p++) {
            if ((out[p] & 0xff) != 0xB8) continue; // invokestatic
            int mref = u2(out, p + 1);
            if (!valid(tags, mref, cpCount, 10)) continue;
            int nat = b[mref];
            if (!valid(tags, nat, cpCount, 12)) continue;
            // 静态方法无参、返回一个对象：返回类型就是下面那个实例方法的宿主类
            String desc = utf8(cls, tags, strOff, strLen, b[nat], cpCount);
            if (desc == null || !desc.startsWith("()L") || !desc.endsWith(";")) continue;
            String ownerName = desc.substring(3, desc.length() - 1);
            if (ownerName.isEmpty() || ownerName.indexOf(';') >= 0) continue;

            if ((out[p + 3] & 0xff) != 0xB6) continue; // invokevirtual
            int vref = u2(out, p + 4);
            if (!valid(tags, vref, cpCount, 10)) continue;
            int vowner = a[vref];
            if (!valid(tags, vowner, cpCount, 7)) continue;
            if (!utf8Is(cls, tags, strOff, strLen, a[vowner], cpCount, ownerName)) continue;
            int vnat = b[vref];
            if (!valid(tags, vnat, cpCount, 12)) continue;
            if (!utf8Is(cls, tags, strOff, strLen, b[vnat], cpCount, "()Z")) continue;

            if ((out[p + 6] & 0xff) != 0x99) continue; // ifeq

            boolean found = false;
            int limit = Math.min(out.length - 3, p + 9 + 32);
            for (int q = p + 9; q <= limit; q++) {
                int op = out[q] & 0xff;
                int sidx;
                if (op == 0x13) { // ldc_w
                    sidx = u2(out, q + 1);
                } else if (op == 0x12) { // ldc
                    sidx = out[q + 1] & 0xff;
                } else {
                    continue;
                }
                if (!valid(tags, sidx, cpCount, 8)) continue;
                if (utf8Is(cls, tags, strOff, strLen, a[sidx], cpCount, MODDED_KEY)) {
                    found = true;
                    break;
                }
            }
            if (!found) continue;

            out[p + 3] = 0x57; // pop
            out[p + 4] = 0x03; // iconst_0
            out[p + 5] = 0x00; // nop
            count++;
        }
        return count;
    }

    private static boolean valid(int[] tags, int idx, int cpCount, int tag) {
        return idx > 0 && idx < cpCount && tags[idx] == tag;
    }

    private static boolean utf8Is(byte[] cls, int[] tags, int[] strOff, int[] strLen,
                                  int idx, int cpCount, String s) {
        if (!valid(tags, idx, cpCount, 1)) return false;
        byte[] want = s.getBytes(StandardCharsets.UTF_8);
        return strLen[idx] == want.length && equalsAt(cls, strOff[idx], want);
    }

    private static String utf8(byte[] cls, int[] tags, int[] strOff, int[] strLen, int idx, int cpCount) {
        if (!valid(tags, idx, cpCount, 1)) return null;
        return new String(cls, strOff[idx], strLen[idx], StandardCharsets.UTF_8);
    }

    private static boolean contains(byte[] data, byte[] pat) {
        outer:
        for (int i = 0; i <= data.length - pat.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (data[i + j] != pat[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static boolean equalsAt(byte[] data, int off, byte[] pat) {
        for (int j = 0; j < pat.length; j++) {
            if (data[off + j] != pat[j]) return false;
        }
        return true;
    }

    private static int u2(byte[] d, int off) {
        return ((d[off] & 0xff) << 8) | (d[off + 1] & 0xff);
    }

    private static void writeU2(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    private static String readText(File f) {
        try {
            InputStream in = new FileInputStream(f);
            try {
                return new String(readAll(in), StandardCharsets.UTF_8).trim();
            } finally {
                in.close();
            }
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeText(File f, String text) throws IOException {
        OutputStream out = new FileOutputStream(f);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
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

    private static void copy(InputStream in, OutputStream out) throws IOException {
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            in.close();
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        InputStream in = new FileInputStream(src);
        try {
            OutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }
}
