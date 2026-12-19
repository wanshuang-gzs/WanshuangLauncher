package com.wanshuang.launcher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;

/**
 * 只为安装 APK 服务的最小 ContentProvider：把 cacheDir 里的文件以 content:// 暴露给系统安装器。
 * targetSdk=28 时直接传 file:// 会抛 FileUriExposedException，所以必须走这里。
 */
public class ApkProvider extends ContentProvider {

    static final String AUTHORITY = "com.movtery.zalithlauncher.v2.apk";

    @Override
    public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws java.io.FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null) throw new java.io.FileNotFoundException("no name");
        // 只允许访问缓存目录，且禁止子路径穿越
        File dir = Core.ctx.getCacheDir();
        File f = new File(dir, name);
        try {
            if (!f.getCanonicalPath().startsWith(dir.getCanonicalPath())) {
                throw new java.io.FileNotFoundException("denied");
            }
        } catch (java.io.IOException e) {
            throw new java.io.FileNotFoundException("denied");
        }
        if (!f.exists()) throw new java.io.FileNotFoundException(name);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri uri) { return "application/vnd.android.package-archive"; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
