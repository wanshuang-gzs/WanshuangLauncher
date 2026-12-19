package com.wanshuang.launcher;

import org.tukaani.xz.XZInputStream;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 归档解包：.zip / .tar.gz / .tar.xz。
 * 安卓没有 tar/xz 命令行，这里用纯 Java 实现（xz 由 org.tukaani:xz 提供）。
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

    /** 最小可用的 tar 解析：普通文件、目录、符号链接，兼容 ustar / pax 头。 */
    static void untar(InputStream in, File dest) throws Exception {
        byte[] header = new byte[512];
        String pendingLongName = null;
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
            long padded = ((size + 511) / 512) * 512;

            switch (type) {
                case 'L': { // GNU 长文件名
                    byte[] buf = new byte[(int) size];
                    readFully(in, buf);
                    skip(in, padded - size);
                    pendingLongName = new String(buf, StandardCharsets.UTF_8).replace("\0", "").trim();
                    break;
                }
                case 'x': case 'g': { // pax 扩展头：跳过（长度信息已在 ustar 头里）
                    skip(in, padded);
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

    private static File safeChild(File dest, String name) throws Exception {
        String clean = name.replace('\\', '/');
        while (clean.startsWith("./")) clean = clean.substring(2);
        if (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.isEmpty()) clean = ".";
        File f = new File(dest, clean);
        // 防目录穿越
        if (!f.getCanonicalPath().startsWith(dest.getCanonicalPath())) {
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