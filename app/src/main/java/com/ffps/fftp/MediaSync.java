package com.ffps.fftp;

import android.content.ContentResolver;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the system media database (the gallery) in sync with changes made over FTP:
 * new and changed files are scanned, deleted or renamed-away paths are removed from the database.
 */
final class MediaSync {
    private static final int MAX_FILES = 2000;

    private MediaSync() {
    }

    static void sync(Context c, File f) {
        String path = f.getAbsolutePath();
        List<String> scan = new ArrayList<String>();
        if (!f.exists()) {
            removeRows(c, path);
            // Scanning a missing path also lets newer Android versions drop a stale entry.
            scan.add(path);
        } else if (f.isDirectory()) {
            collect(f, scan);
        } else {
            scan.add(path);
        }
        if (!scan.isEmpty()) {
            try {
                MediaScannerConnection.scanFile(c, scan.toArray(new String[0]), null, null);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** Removes the row of the path itself and the rows of everything below it. */
    private static void removeRows(Context c, String path) {
        ContentResolver cr = c.getContentResolver();
        Uri uri = MediaStore.Files.getContentUri("external");
        try {
            cr.delete(uri, MediaStore.MediaColumns.DATA + "=?", new String[]{path});
        } catch (RuntimeException ignored) {
        }
        try {
            String like = path.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%";
            cr.delete(uri, MediaStore.MediaColumns.DATA + " LIKE ? ESCAPE '\\'", new String[]{like});
        } catch (RuntimeException ignored) {
        }
    }

    private static void collect(File dir, List<String> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (out.size() >= MAX_FILES) return;
            if (k.isDirectory()) collect(k, out);
            else out.add(k.getAbsolutePath());
        }
    }
}
