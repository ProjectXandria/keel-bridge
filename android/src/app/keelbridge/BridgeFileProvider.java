package app.keelbridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Minimal file provider (v0.11.0) so the system installer can read a
 * staged APK without androidx FileProvider. Serves only .apk files
 * under allowed roots (shared storage / app dirs), read-only.
 */
public class BridgeFileProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    private File resolve(Uri uri) throws FileNotFoundException {
        String path = Uri.decode(uri.getPath());
        if (path == null || !path.toLowerCase().endsWith(".apk"))
            throw new FileNotFoundException("only .apk served");
        File f = new File(path);
        try {
            String canon = f.getCanonicalPath();
            String ext = android.os.Environment
                    .getExternalStorageDirectory().getCanonicalPath();
            String own = getContext().getFilesDir().getCanonicalPath();
            File extFiles = getContext().getExternalFilesDir(null);
            String ownExt = extFiles == null ? own : extFiles.getCanonicalPath();
            if (!canon.startsWith(ext) && !canon.startsWith(own)
                    && !canon.startsWith(ownExt))
                throw new FileNotFoundException("outside allowed roots");
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        if (!f.isFile()) throw new FileNotFoundException(path);
        return f;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolve(uri),
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
        return null;
    }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
