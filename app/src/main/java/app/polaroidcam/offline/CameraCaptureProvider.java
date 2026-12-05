package app.polaroidcam.offline;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Exposes ONE temporary JPEG to the system camera app through a content:// URI.
 *
 * Why a ContentProvider instead of Uri.fromFile(): from Android 7 (API 24) a
 * file:// URI handed to another app throws FileUriExposedException. The usual
 * fix is androidx.core FileProvider, but this project deliberately has no
 * dependencies, so a minimal provider serves the same purpose.
 *
 * The provider is not exported to arbitrary apps: MainActivity grants a one-off
 * write permission on this exact URI with FLAG_GRANT_WRITE_URI_PERMISSION when
 * it launches ACTION_IMAGE_CAPTURE.
 */
public class CameraCaptureProvider extends ContentProvider {

    public static final String AUTHORITY = "app.polaroidcam.offline.camera";
    /** The only URI this provider serves. */
    public static final Uri CONTENT_URI =
            Uri.parse("content://" + AUTHORITY + "/capture.jpg");

    /** Same path MainActivity uses; kept in one place so both sides agree. */
    static File captureFile(android.content.Context ctx) {
        File dir = new File(ctx.getCacheDir(), "camera");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, "capture.jpg");
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!CONTENT_URI.equals(uri)) throw new FileNotFoundException("Unknown URI: " + uri);
        File f = captureFile(getContext());

        // Mode matters. ContentResolver picks the mode it needs:
        //   openOutputStream(...) -> "w" or "wt"   (the camera app writing the photo)
        //   openInputStream(...)  -> "r"           (this app reading it back)
        // An earlier version of this method always deleted and recreated the
        // file, which also ran on the READ path: it wiped the photo that had
        // just been shot and returned a 0-byte descriptor, so the import failed.
        String m = (mode == null) ? "r" : mode;
        int flags;
        if (m.startsWith("r")) {
            if (!f.exists()) throw new FileNotFoundException("No captured photo at " + uri);
            if (f.length() == 0) throw new FileNotFoundException("Captured photo is empty");
            flags = ParcelFileDescriptor.MODE_READ_ONLY;
        } else {
            // Writing (any mode containing w/rw): start from a clean file so a
            // stale previous shot can never be mixed into the new one.
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
            flags = ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE;
        }
        return ParcelFileDescriptor.open(f, flags);
    }

    @Override
    public String getType(Uri uri) {
        return "image/jpeg";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return CONTENT_URI;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }
}
