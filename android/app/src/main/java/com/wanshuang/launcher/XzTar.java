package com.wanshuang.launcher;

import org.tukaani.xz.XZInputStream;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 归档解包：.zip / .tar.gz / .tar.xz。
 * 安卓没有 tar/xz 命令行，这里用纯 Java 实现（xz 由 org.tukaani:xz 提供）。
 *
 * tar 解析支持 ustar / pax / GNU 长文件名，普通文件、目录、
 * 符号链接（失败忽略）、硬链接（复制已解出的目标文件）。
 */
public final class XzTar {

    private XzTar() {}

    /** 按后缀自动选择解包方式。 */
    static void extract(File archive, File dest) throws Exception {
        String n = archive.getName().toLowerCase();
        if (n.endsWith(".zip") || n.endsWith(".mrpack")) unzip(archive, dest);
        else if (n.endsWith(".tar.xz") || n.endsWith(".txz")) {
            try (InputStream in = new XZInputStream(new FileInputStream(archive), 1 << 24)) {
                untar(in, dest);
            }
        } else if (n.endsWith(".tar.gz") || n.endsWith(".tgz")) {
            try (InputStream in = new GZIPInputStream(new FileInputStream(archive), 1 << 16)) {
                untar(in, dest);
            }
        } else if (n.endsWith(".tar")) {
            try (InputStream in = new FileInputStream(archive)) {
                untar(in, dest);
            }
        } else {
            throw new Exception("不支持的压缩格式: " + archive.getName());
        }
    }

    /** 解包 tar.xz 流（内置 JRE 资产等）。 */
    public static void extractTarXz(InputStream in, File dest) throws Exception {
        try (InputStream xz = new XZInputStream(in, 1 << 24)) {
            untar(xz, dest);
        }
    }

    /** 解包 tar.xz 文件。 */
    public static void extractTarXzFile(File archive, File dest) throws Exception {
        InputStream in = new FileInputStream(archive);
        try {
            extractTarXz(in, dest);
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    static void unzip(File zipFile, File dest) throws Exception {
        try (ZipFile zf = new ZipFile(zipFile)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                File out = safeChild(dest, e.getName());
                if (e.isDirectory()) { out.mkdirs(); continue; }
                File p = out.getParentFile();
                if (p != null) p.mkdirs();
                try (InputStream in = zf.getInputStream(e); FileOutputStream fo = new FileOutputStream(out)) {
                    copy(in, fo);
                }
                if (e.getName().contains("bin/")) out.setExecutable(true, false);
            }
        }
    }

    /** 最小可用的 tar 解析：普通文件、目录、符号链接、硬链接，兼容 ustar / pax / GNU 长名。 */
    static void untar(InputStream in, File dest) throws Exception {
        byte[] header = new byte[512];
        String pendingLongName = null;
        String pendingLongLink = null;
        Map<String, String> pendingPax = new HashMap<>();
        Map<String, String> globalPax = new HashMap<>();
        while (true) {
            int read = 0, n;
            while (read < 512 && (n = in.read(header, read, 512 - read)) > 0) read += n;
            if (read < 512) break;
            boolean empty = true;
            for (byte b : header) if (b != 0) { empty = false; break; }
            if (empty) break;

            String name = str(header, 0, 100);
            long size = octal(header, 124, 12);
            char type = (char) header[156];
            int mode = (int) octal(header, 100, 8);
            String linkName = str(header, 157, 100);
            String prefix = str(header, 345, 155);
            if (header[257] == 'u' && header[258] == 's') {
                // POSIX ustar：前缀 + 名字
                if (!prefix.isEmpty()) name = prefix + "/" + name;
            }
            if (pendingLongName != null) {
                name = pendingLongName;
                pendingLongName = null;
            }
            if (pendingLongLink != null) {
                linkName = pendingLongLink;
                pendingLongLink = null;
            }
            if (!pendingPax.isEmpty()) {
                String pPath = pendingPax.get("path");
                if (pPath != null && !pPath.isEmpty()) name = pPath;
                String pLink = pendingPax.get("linkpath");
                if (pLink != null && !pLink.isEmpty()) linkName = pLink;
                String pSize = pendingPax.get("size");
                if (pSize != null && !pSize.isEmpty()) {
                    try { size = Long.parseLong(pSize.trim()); } catch (NumberFormatException ignored) {}
                }
                pendingPax.clear();
            }
            long padded = ((size + 511) / 512) * 512;

            switch (type) {
                case 'L': { // GNU 长文件名
                    byte[] buf = new byte[(int) size];
                    readFully(in, buf);
                    skip(in, padded - size);
                    pendingLongName = new String(buf, StandardCharsets.UTF_8).replace("\0", "").trim();
                    break;
                }
                case 'K': { // GNU 长链接名
                    byte[] buf = new byte[(int) size];
                    readFully(in, buf);
                    skip(in, padded - size);
                    pendingLongLink = new String(buf, StandardCharsets.UTF_8).replace("\0", "").trim();
                    break;
                }
                case 'x': case 'X': case 'g': { // pax 扩展头
                    byte[] buf = new byte[(int) size];
                    readFully(in, buf);
                    skip(in, padded - size);
                    Map<String, String> pax = parsePax(new String(buf, StandardCharsets.UTF_8));
                    if (type == 'g') globalPax.putAll(pax);
                    else pendingPax.putAll(globalPax);
                    pendingPax.putAll(pax);
                    break;
                }
                case '5': {
                    File dir = safeChild(dest, name);
                    dir.mkdirs();
                    skip(in, padded);
                    break;
                }
                case '2': { // 符号链接：能建就建，失败就忽略
                    File link = safeChild(dest, name);
                    File parent = link.getParentFile();
                    if (parent != null) parent.mkdirs();
                    try {
                        if (link.exists()) link.delete();
                        android.system.Os.symlink(linkName, link.getAbsolutePath());
                    } catch (Throwable ignored) {}
                    skip(in, padded);
                    break;
                }
                case '1': { // 硬链接：tar 里是同一份数据的别名，直接复制已解出的目标
                    File out = safeChild(dest, name);
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    copyFile(safeChild(dest, linkName), out);
                    skip(in, padded);
                    break;
                }
                default: { // '0' 普通文件
                    File out = safeChild(dest, name);
                    if (out.isDirectory()) { skip(in, padded); break; }
                    File p = out.getParentFile();
                    if (p != null) p.mkdirs();
                    try (FileOutputStream fo = new FileOutputStream(out)) {
                        long remain = size;
                        byte[] buf = new byte[64 * 1024];
                        while (remain > 0) {
                            int want = (int) Math.min(buf.length, remain);
                            int got = in.read(buf, 0, want);
                            if (got <= 0) break;
                            fo.write(buf, 0, got);
                            remain -= got;
                        }
                    }
                    skip(in, padded - size);
                    // 保留可执行位：JRE 的 bin/* 必须可执行
                    boolean exec = (mode & 0111) != 0;
                    if (exec || name.contains("/bin/") || name.startsWith("bin/")) {
                        out.setExecutable(true, false);
                    }
                    break;
                }
            }
        }
    }

    /** 解析 pax 扩展头记录（"%d key=value\n"，数字是记录总长）。 */
    private static Map<String, String> parsePax(String content) {
        Map<String, String> out = new HashMap<>();
        int i = 0;
        int len = content.length();
        while (i < len) {
            int sp = content.indexOf(' ', i);
            if (sp < 0) break;
            int recordLen;
            try {
                recordLen = Integer.parseInt(content.substring(i, sp).trim());
            } catch (NumberFormatException e) {
                break;
            }
            if (recordLen <= 0 || i + recordLen > len) break;
            int lineEnd = -1;
            for (int j = i + recordLen - 1; j >= i; j--) {
                if (content.charAt(j) == '\n') { lineEnd = j; break; }
            }
            int end = lineEnd >= 0 ? lineEnd : i + recordLen;
            String record = content.substring(sp + 1, end);
            int eq = record.indexOf('=');
            if (eq > 0) out.put(record.substring(0, eq), record.substring(eq + 1));
            i = i + recordLen;
        }
        return out;
    }

    private static void copyFile(File src, File dst) {
        if (!src.isFile()) return;
        try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException ignored) {}
    }

    private static File safeChild(File dest, String name) throws Exception {
        String clean = name.replace('\\', '/');
        while (clean.startsWith("./")) clean = clean.substring(2);
        if (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.isEmpty()) clean = ".";
        // 文本级防目录穿越：任何 ".." 组件都直接拒绝
        for (String part : clean.split("/")) {
            if ("..".equals(part)) throw new Exception("非法的归档路径: " + name);
        }
        File f = new File(dest, clean);
        // 双保险：规范路径必须在目标目录内（目录本身或其子路径）
        String canonical = f.getCanonicalPath();
        String root = dest.getCanonicalPath();
        if (!canonical.equals(root) && !canonical.startsWith(root + File.separator)) {
            throw new Exception("非法的归档路径: " + name);
        }
        return f;
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long octal(byte[] b, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            int d = b[i] & 0xff;
            if (d == 0 || d == ' ') continue;
            if (d < '0' || d > '7') break;
            v = v * 8 + (d - '0');
        }
        return v;
    }

    private static void copy(InputStream in, FileOutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0, n;
        while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
    }

    private static void skip(InputStream in, long n) throws IOException {
        long left = n;
        byte[] buf = new byte[8192];
        while (left > 0) {
            int got = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (got <= 0) break;
            left -= got;
        }
    }
}
