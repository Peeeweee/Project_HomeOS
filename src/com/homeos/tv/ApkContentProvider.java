package com.homeos.tv;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Zero-dependency ContentProvider so HomeOS OTA Self-Updater can hand dropped/downloaded
 * .apk files to Android TV's native package installer without FileUriExposedException.
 */
public class ApkContentProvider extends ContentProvider {
    public static final String AUTHORITY = "com.homeos.tv.apkprovider";

    public static Uri uriForFileName(String fileName) {
        return new Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath(fileName)
            .build();
    }

    public static File getDropzoneDir(Context ctx) {
        File ext = ctx.getExternalFilesDir("Dropzone");
        File dir = ext != null ? ext : new File(ctx.getFilesDir(), "Dropzone");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || uri == null) throw new FileNotFoundException("No context");
        String seg = uri.getLastPathSegment();
        if (seg == null || seg.contains("..") || seg.contains("/") || seg.contains("\\") || !seg.toLowerCase().endsWith(".apk")) {
            throw new FileNotFoundException("Invalid APK name");
        }
        File target = new File(getDropzoneDir(ctx), seg);
        if (!target.exists() || !target.isFile()) {
            throw new FileNotFoundException("APK not found: " + seg);
        }
        return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] sa) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}
