package com.deepfish.xiaohei;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;

/**
 * 把 cacheDir/ota/xiaohei-pet.apk 以 content:// 暴露给系统安装器。
 * Android 7+ 传 file:// 会抛 FileUriExposedException，项目不依赖 androidx，
 * 故不引 FileProvider，自己写最小 provider。靠 Intent 临时授权，不 exported。
 */
public class ApkProvider extends ContentProvider {

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) {
        android.content.Context ctx = getContext();
        if (ctx == null) return null;
        File f = OtaUpdater.apkFile(ctx);
        if (!f.isFile()) return null;
        if (!("/ota/" + f.getName()).equals(uri.getPath())) return null;
        try {
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (Exception e) { return null; }
    }

    @Override public String getType(Uri uri) { return "application/vnd.android.package-archive"; }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) { return null; }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
