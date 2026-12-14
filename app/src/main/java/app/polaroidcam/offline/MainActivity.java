package app.polaroidcam.offline;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_CAMERA = 104;
    private static final int REQ_FILE_CHOOSER = 102;
    private static final int REQ_SAVE_PERM = 103;
    private static final int REQ_LOCATION_PERM = 105;

    private WebView webView;
    private SimpleWebServer server;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean usedFileFallback;
    private Uri pendingCameraUri;

    /** One position per shot; see OneShotLocation. */
    private OneShotLocation location;

    /** Position belonging to the current photo (already stamped into its bytes). */
    private boolean hasFix;
    private double fixLat;
    private double fixLon;
    private long fixTime;

    /** Called from overlay.js: writes a base64 image into the system gallery */
    public class Bridge {
        @android.webkit.JavascriptInterface
        public void saveImageToGallery(final String dataUrl, final String fileName) {
            runOnUiThread(new Runnable() {
                public void run() { doSave(dataUrl, fileName); }
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(new Runnable() {
                public void run() { toastMsg(msg); }
            });
        }

        /** Called from main.js: hand photo taking to the system camera app */
        @JavascriptInterface
        public void openSystemCamera() {
            runOnUiThread(new Runnable() {
                public void run() { launchSystemCamera(); }
            });
        }
    }

    /** Launch the device's default camera app through MediaStore.ACTION_IMAGE_CAPTURE */
    private void launchSystemCamera() {
        try {
            // Drop the coordinates of the previous photo: a shot must never be
            // stamped with the place of the shot before it.
            hasFix = false;
            // Start looking for a position now, so the fix has the whole time
            // the camera app is open to arrive. Without permission this is a
            // no-op and the photo is simply saved without coordinates.
            if (location != null) location.start();

            // A content:// URI is required from Android 7 onwards; a file:// URI
            // would throw FileUriExposedException when the camera app opens it.
            pendingCameraUri = CameraCaptureProvider.CONTENT_URI;

            Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            intent.putExtra(MediaStore.EXTRA_OUTPUT, pendingCameraUri);
            // Grant the camera app a one-off write access to this single URI.
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, REQ_CAMERA);
        } catch (Exception e) {
            pendingCameraUri = null;
            toastMsg("No camera app is available: " + e.getMessage());
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Location exists for a single purpose: stamping one position into the
        // metadata of each photo. It is checked on every launch and the system
        // is asked whenever it is missing. Refusing changes nothing else - the
        // camera works and photos are saved, only without coordinates.
        location = new OneShotLocation(this);
        requestLocationPermission();

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        // Locked viewport, all zooming disabled
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(false);
        s.setLoadWithOverviewMode(false);

        // No disk cache. Every asset is already inside the APK and is served
        // from memory by SimpleWebServer, so a disk cache only duplicates data.
        // Chromium never reclaims per-origin caches on its own, which used to
        // grow app storage without bound. LOAD_NO_CACHE + clearCache() below
        // keep the WebView data directory at a constant size.
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        webView.setOverScrollMode(WebView.OVER_SCROLL_NEVER);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = cb;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                try {
                    startActivityForResult(Intent.createChooser(intent, "Choose Photo"), REQ_FILE_CHOOSER);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) { return true; }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("http".equals(u.getScheme()) || "https".equals(u.getScheme())) {
                    if (u.getHost() != null && (u.getHost().equals("127.0.0.1") || u.getHost().equals("localhost"))) {
                        return false;  // Allow local resources
                    }
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, u));
                    } catch (Exception ignored) {}
                    return true;
                }
                return false;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                // If the local server is unavailable, fall back to file:// so the app never shows a blank screen
                if (request.isForMainFrame() && !usedFileFallback) {
                    usedFileFallback = true;
                    view.loadUrl("file:///android_asset/www/index.html");
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                injectScrollLock(view);
            }
        });

        // Fallback: download requests from <a download> inside the page
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String ua, String disposition,
                                        String mime, long len) {
                // Same byte-exact path as the bridge: no Bitmap, no re-encode
                if (url != null && url.startsWith("data:")) {
                    saveDataUrl(url, "polaroid_" + stamp() + ".png");
                }
            }
        });

        // Local HTTP server: 127.0.0.1 counts as a secure origin, which getUserMedia (camera) requires
        try {
            server = new SimpleWebServer(this, getAssets(), "www");
            int port = server.start();
            runStorageCleanup();
            webView.loadUrl("http://127.0.0.1:" + port + "/index.html");
        } catch (Exception e) {
            toastMsg("Failed to start the local server:" + e.getMessage());
            webView.loadUrl("file:///android_asset/www/index.html");
        }
    }

    /**
     * Reclaim anything the WebView left behind on previous runs.
     *
     * The page only ever loads local assets and never logs in, so there is no
     * state worth persisting between launches. Dropping cache and website data
     * on startup (and again on exit) keeps the app's storage footprint flat no
     * matter how many photos are taken.
     */
    private void runStorageCleanup() {
        try {
            webView.clearCache(true);
            android.webkit.WebStorage.getInstance().deleteAllData();
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.flush();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                android.webkit.CookieManager.getInstance().flush();
            }
        } catch (Exception ignored) {
        }
    }

    private String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private void injectScrollLock(WebView view) {
        view.evaluateJavascript(
            "(function(){try{" +
            "var meta=document.querySelector('meta[name=viewport]');" +
            "if(meta)meta.setAttribute('content','width=device-width,initial-scale=1,maximum-scale=1,minimum-scale=1,user-scalable=no,viewport-fit=cover');" +
            "var d=document;d.documentElement.style.overflow='hidden';" +
            "d.addEventListener('touchstart',function(e){if(e.touches.length>1)e.preventDefault();},{passive:false});" +
            "d.addEventListener('touchmove',function(e){if(e.touches.length>1)e.preventDefault();},{passive:false});" +
            "d.addEventListener('gesturestart',function(e){e.preventDefault();});" +
            "d.addEventListener('gesturechange',function(e){e.preventDefault();});" +
            "}catch(err){}})();", null);
    }

    // ------------------------------------------------------------ Permissions

    private boolean has(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    /** Asks for the location permission whenever it is missing; ignoring it is fine. */
    private void requestLocationPermission() {
        if (location == null || location.canLocate()) return;
        requestPermissions(new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION_PERM);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_LOCATION_PERM) {
            if (location != null && location.canLocate()) {
                toastMsg("Location on - new photos will carry their coordinates");
            } else {
                toastMsg("Location off - photos will be saved without coordinates");
            }
            return;
        }
        if (code == REQ_SAVE_PERM) {
            boolean ok = results.length > 0;
            for (int r : results) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
            if (ok && pendingSave != null) doSave(pendingSave[0], pendingSave[1]);
            else if (!ok) toastMsg("Storage permission was not granted, so the photo cannot be saved to the gallery");
            pendingSave = null;
        }
    }

    private String[] pendingSave;

    // ------------------------------------------------------------ Save to gallery

    private void doSave(String dataUrl, String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) fileName = "polaroid_" + stamp() + ".png";
        if (Build.VERSION.SDK_INT <= 28 && !has(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            pendingSave = new String[]{dataUrl, fileName};
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_SAVE_PERM);
            return;
        }
        saveDataUrl(dataUrl, fileName);
    }

    /**
     * Writes the already-encoded image bytes straight to the gallery.
     *
     * The bytes that arrive from the page ARE the finished Polaroid, so they are
     * copied verbatim. Earlier versions decoded them into a Bitmap and
     * re-encoded with Bitmap.compress(), which (a) rewrote the user's photo
     * instead of keeping it untouched and (b) allocated a full
     * 1080x1296x4 = 5.6 MB ARGB_8888 bitmap in the native heap for EVERY saved
     * photo. Those bitmaps only go away when the GC gets around to them, so
     * repeated saves made the app's memory footprint climb. Streaming the bytes
     * avoids both problems: no re-encode, no bitmap, fixed memory cost.
     */
    private void saveBytes(byte[] bytes, String fileName, String mime) {
        try {
            // Coordinates for this shot, if any, are spliced into the metadata
            // here - the image bytes themselves stay exactly as delivered.
            byte[] payload = stampLocation(bytes, mime);
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                cv.put(MediaStore.Images.Media.MIME_TYPE, mime);
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Polaroid");
                cv.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new IllegalStateException("Could not create the gallery entry");
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) throw new IllegalStateException("Could not open the gallery entry");
                os.write(payload);         // byte-exact copy, no re-encoding
                os.flush();
                os.close();
                cv.clear();
                cv.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, cv, null, null);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "Polaroid");
                if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("Could not create the directory");
                File out = new File(dir, fileName);
                FileOutputStream fos = new FileOutputStream(out);
                fos.write(payload);        // byte-exact copy, no re-encoding
                fos.flush();
                fos.close();
                sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(out)));
            }
            toastMsg("Saved to gallery: Pictures/Polaroid" + (hasFix ? " (with coordinates)" : ""));
        } catch (Exception e) {
            toastMsg("Save failed:" + e.getMessage());
        }
    }

    /** Reads a "data:image/png;base64,...." URL and stores it without touching the image data */
    private void saveDataUrl(String dataUrl, String fileName) {
        try {
            if (dataUrl == null || !dataUrl.startsWith("data:")) {
                throw new IllegalArgumentException("Unsupported image data");
            }
            int comma = dataUrl.indexOf(',');
            if (comma < 0) throw new IllegalArgumentException("Malformed image data");

            String header = dataUrl.substring(5, comma);          // e.g. image/png;base64
            boolean isBase64 = header.contains("base64");
            String mime = header.split(";")[0];
            if (mime.isEmpty()) mime = "image/png";

            String payload = dataUrl.substring(comma + 1);
            byte[] bytes = isBase64
                    ? Base64.decode(payload, Base64.DEFAULT)
                    : Uri.decode(payload).getBytes("UTF-8");
            if (bytes.length == 0) throw new IllegalArgumentException("Empty image data");

            saveBytes(bytes, ensureExtension(fileName, mime), mime);
        } catch (Exception e) {
            toastMsg("Save failed:" + e.getMessage());
        }
    }

    /** Gives the file the extension that matches its MIME type */
    private String ensureExtension(String fileName, String mime) {
        String ext = "image/jpeg".equals(mime) ? ".jpg"
                : "image/webp".equals(mime) ? ".webp" : ".png";
        if (fileName == null || fileName.trim().isEmpty()) {
            return "polaroid_" + stamp() + ext;
        }
        return fileName.contains(".") ? fileName : fileName + ext;
    }

    private void toastMsg(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CAMERA) {
            Uri photo = pendingCameraUri;
            pendingCameraUri = null;

            // One position for this shot, or none. Runs even when the user
            // backed out of the camera so the listener is always removed again.
            applyShotLocation();

            if (resultCode == RESULT_OK) {
                byte[] jpeg = null;

                // Path 1: the camera app wrote the full-resolution JPEG to the
                // content:// URI we supplied. This is the normal case.
                if (photo != null) {
                    try {
                        jpeg = decodePhoto(photo);
                    } catch (Exception e) {
                        jpeg = null;
                    }
                }

                // Path 2: some camera apps ignore EXTRA_OUTPUT and return only a
                // small thumbnail Bitmap in the result Intent. Use that instead
                // so taking a photo still works on those devices.
                if (jpeg == null && data != null && data.getExtras() != null) {
                    Object thumb = data.getExtras().get("data");
                    if (thumb instanceof Bitmap) {
                        jpeg = encodeJpeg((Bitmap) thumb);
                    }
                }

                // Path 3: some camera apps return the photo in data.getData()
                // as their own content:// URI instead of writing to EXTRA_OUTPUT.
                if (jpeg == null && data != null && data.getData() != null) {
                    try {
                        jpeg = decodePhoto(data.getData());
                    } catch (Exception e) {
                        jpeg = null;
                    }
                }

                if (jpeg != null && jpeg.length > 0) {
                    deliverPhotoToPage(jpeg);
                } else {
                    toastMsg("The camera app did not return a usable photo");
                }
            }

            // Delete the temporary file so camera shots do not pile up in the
            // app's internal storage.
            //noinspection ResultOfMethodCallIgnored
            CameraCaptureProvider.captureFile(this).delete();
            return;
        }
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] res = null;
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    res = new Uri[]{data.getData()};
                }
                filePathCallback.onReceiveValue(res);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    /**
     * Reads the JPEG the system camera wrote, downsamples it to at most 1280 px
     * on the long side and returns a base64 data URL for the page's canvas.
     * Downsampling here bounds memory; the finished Polaroid is still saved
     * byte-exact and is never re-encoded by this method.
     */
    /**
     * Picks up the position collected for the shot that just came back.
     *
     * The values are kept for the rest of the shot's lifetime: the page composes
     * its Polaroid a moment later and the coordinates are written again into the
     * finished file on save. When nothing usable arrived the photo is delivered
     * without coordinates instead of being held back.
     */
    private void applyShotLocation() {
        if (location == null) return;
        double[] fix = location.take();
        if (fix == null) {
            hasFix = false;
            return;
        }
        fixLat = fix[0];
        fixLon = fix[1];
        fixTime = (long) fix[2];
        hasFix = true;
    }

    /**
     * Adds the shot's coordinates to the image metadata, leaving the pixels
     * completely untouched (no decode, no re-encode - see PhotoGps).
     */
    private byte[] stampLocation(byte[] image, String mime) {
        if (!hasFix || image == null || image.length == 0) return image;
        return PhotoGps.withLocation(image, mime, fixLat, fixLon, fixTime);
    }

    /**
     * Reads the photo the system camera took and returns it as JPEG bytes.
     *
     * The image is downsampled to at most 1280 px on the long side so a modern
     * camera's 12 MP file cannot blow up the heap. This is a resolution cap
     * only - the finished Polaroid is still composed by the page and saved
     * byte-exact.
     */
    private byte[] decodePhoto(Uri uri) {
        try {
            byte[] raw = readAll(getContentResolver().openInputStream(uri));
            if (raw == null || raw.length == 0) return null;

            // Decode just the size first so large camera photos do not blow up
            // the heap. EXIF rotation is applied by most camera apps when they
            // write to EXTRA_OUTPUT, so no manual rotation is needed here.
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            final int MAX = 1280;
            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / sample > MAX) sample *= 2;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bitmap == null) return null;

            byte[] jpeg = encodeJpeg(bitmap);
            bitmap.recycle();
            return jpeg;
        } catch (Exception e) {
            return null;
        }
    }

    /** Encodes a Bitmap as JPEG bytes */
    private byte[] encodeJpeg(Bitmap bitmap) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Hands the photo to the page.
     *
     * The JPEG is published through the local HTTP server and the page is told
     * to fetch it from there. Inlining the photo as a base64 data URL instead
     * would mean pushing ~0.5-1 MB through evaluateJavascript(), which travels
     * over Binder and is capped at roughly 1 MB per transaction - that is what
     * made the import fail intermittently. A short URL has no such limit.
     */
    private void deliverPhotoToPage(byte[] jpeg) {
        try {
            if (server == null) {
                toastMsg("The local server is not running");
                return;
            }
            // Coordinates are spliced into the JPEG on the way to the page, so
            // even a long-press save of the preview keeps them. The bytes are
            // copied verbatim, nothing is re-encoded.
            server.setPendingPhoto(stampLocation(jpeg, "image/jpeg"));
            String url = "http://127.0.0.1:" + server.getPort() + SimpleWebServer.PHOTO_PATH;
            webView.evaluateJavascript(
                    "window.onSystemCameraPhoto && window.onSystemCameraPhoto('" + url + "')", null);
        } catch (Exception e) {
            toastMsg("Could not hand the photo to the page: " + e.getMessage());
        }
    }

    private byte[] readAll(InputStream in) throws java.io.IOException {
        if (in == null) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        // Release the page and everything it holds (the current photo's base64
        // data URL, the canvas bitmap, Blobs) so nothing survives into the next
        // launch. The photo wall is gone, so at most one photo exists at a time
        // and this also drops the legacy WebView data written by older versions.
        if (webView != null) {
            try {
                // Ask the page to drop its photo first, while it is still alive:
                // this frees the ~1.4 MB base64 string and clears the canvas
                // immediately instead of waiting for the process to exit.
                webView.evaluateJavascript(RELEASE_PHOTO_JS, null);
                webView.stopLoading();
                webView.loadUrl("about:blank");
                runStorageCleanup();
                webView.removeAllViews();
                webView.destroy();
            } catch (Exception ignored) {
            }
            webView = null;
        }
        if (server != null) server.stop();
        // No reason to keep listening for a position once the app is gone.
        if (location != null) location.stop();
        // One-time sweep of anything older builds may have left on disk.
        purgeLegacyFiles();
        super.onDestroy();
    }

    /**
     * Asks the page to release the photo it is currently holding: the Download
     * button, the stored data URL and the canvas pixels. Called when the app is
     * being torn down so the previous photo never carries over.
     */
    private static final String RELEASE_PHOTO_JS =
            "(function(){try{" +
            "var b=document.getElementById('smallScreenDownloadBtn');if(b)b.parentNode.removeChild(b);" +
            "var c=document.getElementById('polaroidCanvas');" +
            "if(c){var g=c.getContext('2d');if(g)g.clearRect(0,0,c.width,c.height);}" +
            "var im=document.querySelectorAll('img');" +
            "for(var i=0;i<im.length;i++){if(im[i].src&&im[i].src.indexOf('data:')===0)im[i].src='';}" +
            "}catch(e){}})();";

    /**
     * Removes files earlier versions of this app wrote into its own data dir.
     *
     * The first builds shipped a photo wall and cached it under the WebView data
     * directory, keyed by the (then random) server port. Those copies are dead
     * weight now, so they are deleted once at shutdown. Only the app's own
     * private directory is touched - the photos saved to
     * Pictures/Polaroid are never removed.
     */
    private void purgeLegacyFiles() {
        try {
            File data = getFilesDir().getParentFile();
            if (data == null) return;
            deleteMatching(new File(data, "app_webview"), "photowall");
            deleteMatching(new File(data, "cache"), "photowall");
            deleteMatching(new File(data, "app_webview"), "photo-wall");
        } catch (Exception ignored) {
        }
    }

    private void deleteMatching(File dir, String needle) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                deleteMatching(f, needle);
            } else if (f.getName().toLowerCase(Locale.US).contains(needle)) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }
}
