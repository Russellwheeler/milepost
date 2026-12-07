package uk.russ.mileposts;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mileposts: the milepost website in an app, plus the one thing a website can't do on Android —
 * read the location saved in photos. The page calls window.MilepostApp (Bridge below); photo files
 * are handed to the page at https://russellwheeler.github.io/milepost/__app/photo/<id>.
 */
public class MainActivity extends Activity {
    static final String HOST = "russellwheeler.github.io";
    static final String BASE = "https://" + HOST + "/milepost/";
    static final String PHOTO_PATH = "/milepost/__app/photo/";
    static final int REQ_PERMS = 1, REQ_PICK = 2, REQ_GEO = 3;
    static final int BLUE = Color.rgb(0x12, 0x40, 0x7c);

    WebView web;
    final Map<String, Uri> photos = new ConcurrentHashMap<>();
    final List<Uri> pending = Collections.synchronizedList(new ArrayList<>());
    final ExecutorService bg = Executors.newSingleThreadExecutor();
    final AtomicInteger seq = new AtomicInteger();
    ValueCallback<Uri[]> chooser;
    String geoOrigin;
    GeolocationPermissions.Callback geoCb;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(BLUE);
        getWindow().setNavigationBarColor(BLUE);

        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setSupportMultipleWindows(false);
        s.setGeolocationEnabled(true);
        s.setUserAgentString(s.getUserAgentString() + " MilepostsApp/" + BuildConfigVersion());
        web.addJavascriptInterface(new Bridge(), "MilepostApp");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (isOurs(u)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;     // other sites (GitHub, Google Maps…) open in their own app or the browser
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return photoResponse(r.getUrl());
            }
        });
        // requests made through the site's service worker don't pass through the WebViewClient
        ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebResourceRequest r) {
                return photoResponse(r.getUrl());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            // the map's "my location" button: ask Android for location the first time, then let the page have it
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                if (has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                    cb.invoke(origin, true, false);
                    return;
                }
                geoOrigin = origin;
                geoCb = cb;
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_GEO);
            }

            // "Choose photos" on the page: pick with Android's own chooser, then hand the photos over
            // the same way as shared ones, so the app can read their locations.
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams fp) {
                if (chooser != null) chooser.onReceiveValue(null);
                chooser = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.setType("image/*");
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(Intent.createChooser(i, "Choose milepost photos"), REQ_PICK);
                    return true;
                } catch (Exception e) {
                    chooser = null;
                    return false;
                }
            }
        });

        boolean shared = collect(getIntent());
        web.loadUrl(shared ? BASE + "upload.html?app=1" : BASE);
    }

    WebResourceResponse photoResponse(Uri u) {
        String path = u.getPath();
        if (!HOST.equals(u.getHost()) || path == null || !path.startsWith(PHOTO_PATH)) return null;
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-store");
        Uri p = photos.get(u.getLastPathSegment());
        try {
            if (p == null) throw new IllegalArgumentException("unknown photo");
            String mime = getContentResolver().getType(p);
            return new WebResourceResponse(mime != null ? mime : "image/jpeg", null, 200, "OK", h, open(p));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", h, new ByteArrayInputStream(new byte[0]));
        }
    }

    String BuildConfigVersion() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { return "1"; }
    }

    boolean isOurs(Uri u) {
        String p = u.getPath();
        return "https".equals(u.getScheme()) && HOST.equals(u.getHost()) && p != null && p.startsWith("/milepost");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!collect(intent)) return;
        String url = web.getUrl();
        if (url != null && url.contains("/upload.html")) js("window.appPull&&appPull()");
        else web.loadUrl(BASE + "upload.html?app=1");
    }

    /** Remember photos shared to the app; true if there were any. */
    @SuppressWarnings("deprecation")
    boolean collect(Intent in) {
        if (in == null) return false;
        String a = in.getAction();
        int before = pending.size();
        if (Intent.ACTION_SEND.equals(a)) {
            Parcelable p = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (p instanceof Uri) pending.add((Uri) p);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Parcelable> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) for (Parcelable p : l) if (p instanceof Uri) pending.add((Uri) p);
        }
        if (pending.size() == before) fromClip(in.getClipData());
        in.setAction(null);     // don't take them again if the activity is recreated
        return pending.size() > before;
    }

    void fromClip(ClipData c) {
        if (c == null) return;
        for (int i = 0; i < c.getItemCount(); i++) {
            Uri u = c.getItemAt(i).getUri();
            if (u != null) pending.add(u);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK) return;
        if (chooser != null) { chooser.onReceiveValue(null); chooser = null; }
        if (res != RESULT_OK || data == null) return;
        int before = pending.size();
        fromClip(data.getClipData());
        if (pending.size() == before && data.getData() != null) pending.add(data.getData());
        if (pending.size() > before) js("window.appPull&&appPull()");
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (req == REQ_PERMS) js("window.appAccess&&appAccess()");
        if (req == REQ_GEO && geoCb != null) {
            boolean ok = false;
            for (int r : results) ok |= r == PackageManager.PERMISSION_GRANTED;
            geoCb.invoke(geoOrigin, ok, false);
            geoCb = null;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    void js(String code) { web.post(() -> web.evaluateJavascript(code, null)); }

    void send(String fn, JSONArray list, String arg) {
        js("window." + fn + "&&" + fn + "(" + list + "," + JSONObject.quote(arg) + ")");
    }

    boolean has(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    // ---------- reading photos, with their location if Android allows it ----------

    /** A MediaStore address for the photo if there is one: only those can be opened with their location. */
    Uri toMedia(Uri u) {
        if ("media".equals(u.getAuthority())) return u;
        try {
            if (DocumentsContract.isDocumentUri(this, u)) {
                Uri m = MediaStore.getMediaUri(this, u);
                if (m != null) return m;
            }
        } catch (Exception ignored) { }
        // Google Photos shares addresses with the MediaStore one tucked inside
        String s = Uri.decode(u.toString());
        int i = s.indexOf("content://media/");
        if (i >= 0) {
            String t = s.substring(i);
            int end = t.indexOf("/ORIGINAL");
            if (end < 0) end = t.indexOf("/ACTUAL");
            if (end > 0) t = t.substring(0, end);
            return Uri.parse(t);
        }
        return null;
    }

    InputStream open(Uri u) throws Exception {
        ContentResolver cr = getContentResolver();
        if (has(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
            Uri m = toMedia(u);
            if (m != null) {
                try {
                    InputStream in = cr.openInputStream(MediaStore.setRequireOriginal(m));
                    if (in != null) return in;
                } catch (Exception ignored) { }
            }
        }
        InputStream in = cr.openInputStream(u);
        if (in == null) throw new IllegalStateException("cannot open");
        return in;
    }

    ParcelFileDescriptor openFd(Uri u) throws Exception {
        ContentResolver cr = getContentResolver();
        if (has(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
            Uri m = toMedia(u);
            if (m != null) {
                try { return cr.openFileDescriptor(MediaStore.setRequireOriginal(m), "r"); }
                catch (Exception ignored) { }
            }
        }
        return cr.openFileDescriptor(u, "r");
    }

    /** Adds lat/lon from the photo's EXIF, if it has them. Tries the same original stream the page gets first. */
    void addLocation(Uri u, JSONObject o) {
        float[] ll = new float[2];
        boolean found = false;
        String why = "";
        try (InputStream in = new java.io.BufferedInputStream(open(u), 1 << 16)) {
            found = new ExifInterface(in).getLatLong(ll);
        } catch (Exception e) { why = "stream: " + e; }
        if (!found) {
            try (ParcelFileDescriptor fd = openFd(u)) {
                if (fd != null) found = new ExifInterface(fd.getFileDescriptor()).getLatLong(ll);
            } catch (Exception e) { why += " fd: " + e; }
        }
        try {
            if (found && !(ll[0] == 0 && ll[1] == 0)) { o.put("lat", (double) ll[0]); o.put("lon", (double) ll[1]); }
            else if (!why.isEmpty()) o.put("why", why);
        } catch (Exception ignored) { }
    }

    JSONObject describeShared(Uri u) {
        JSONObject o = new JSONObject();
        try {
            String id = "s" + seq.incrementAndGet();
            photos.put(id, u);
            o.put("id", id);
            String name = null; long size = -1;
            try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    name = c.getString(0);
                    if (!c.isNull(1)) size = c.getLong(1);
                }
            } catch (Exception ignored) { }
            o.put("name", name != null ? name : "photo.jpg");
            if (size >= 0) o.put("size", size);
            String mime = getContentResolver().getType(u);
            if (mime != null) o.put("mime", mime);
            Uri m = toMedia(u);
            if (m != null && has(Manifest.permission.READ_MEDIA_IMAGES)) {
                try (Cursor c = getContentResolver().query(m, new String[]{MediaStore.Images.Media.DATE_TAKEN}, null, null, null)) {
                    if (c != null && c.moveToFirst() && !c.isNull(0)) o.put("t", c.getLong(0));
                } catch (Exception ignored) { }
            }
            addLocation(u, o);
        } catch (Exception ignored) { }
        return o;
    }

    JSONArray findDay(String day) {
        JSONArray out = new JSONArray();
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.UK);
            Calendar c = Calendar.getInstance();
            c.setTime(f.parse(day));
            long start = c.getTimeInMillis();
            c.add(Calendar.DAY_OF_MONTH, 1);
            long end = c.getTimeInMillis();
            Uri coll = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
            String[] proj = {MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.MIME_TYPE, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.DATE_TAKEN};
            String sel = MediaStore.Images.Media.DATE_TAKEN + ">=? AND " + MediaStore.Images.Media.DATE_TAKEN + "<?";
            try (Cursor cur = getContentResolver().query(coll, proj, sel,
                    new String[]{String.valueOf(start), String.valueOf(end)}, MediaStore.Images.Media.DATE_TAKEN + " ASC")) {
                while (cur != null && cur.moveToNext()) {
                    Uri u = ContentUris.withAppendedId(coll, cur.getLong(0));
                    String id = "m" + cur.getLong(0);
                    photos.put(id, u);
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    o.put("name", cur.getString(1) != null ? cur.getString(1) : "photo.jpg");
                    if (cur.getString(2) != null) o.put("mime", cur.getString(2));
                    o.put("size", cur.getLong(3));
                    o.put("t", cur.getLong(4));
                    addLocation(u, o);
                    out.put(o);
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    String[] wantedPerms() {
        List<String> l = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.READ_MEDIA_IMAGES);
        else l.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        if (Build.VERSION.SDK_INT >= 34) l.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        l.add(Manifest.permission.ACCESS_MEDIA_LOCATION);
        return l.toArray(new String[0]);
    }

    /** What the page can call, as window.MilepostApp. */
    class Bridge {
        @JavascriptInterface
        public String version() { return BuildConfigVersion(); }

        // "Download for Google Maps": save a text file the page made into Downloads, then offer to share it (e.g. to Drive)
        @JavascriptInterface
        public String saveText(String name, String mime, String text) {
            try {
                String safe = name.replaceAll("[^A-Za-z0-9._ -]", "_");
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                v.put(MediaStore.Downloads.MIME_TYPE, mime);
                Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (u == null) return "error";
                try (OutputStream o = getContentResolver().openOutputStream(u)) {
                    o.write(text.getBytes(StandardCharsets.UTF_8));
                }
                runOnUiThread(() -> {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType(mime);
                    i.putExtra(Intent.EXTRA_STREAM, u);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try { startActivity(Intent.createChooser(i, "Send the map file to…")); } catch (Exception ignored) { }
                });
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String access() {
            JSONObject o = new JSONObject();
            try {
                boolean media = Build.VERSION.SDK_INT >= 33 ? has(Manifest.permission.READ_MEDIA_IMAGES)
                        : has(Manifest.permission.READ_EXTERNAL_STORAGE);
                boolean partial = Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
                o.put("media", media);
                o.put("partial", partial);
                o.put("loc", has(Manifest.permission.ACCESS_MEDIA_LOCATION));
            } catch (Exception ignored) { }
            return o.toString();
        }

        @JavascriptInterface
        public void askAccess() { runOnUiThread(() -> requestPermissions(wantedPerms(), REQ_PERMS)); }

        @JavascriptInterface
        public void takeShared() {
            bg.execute(() -> {
                List<Uri> l;
                synchronized (pending) { l = new ArrayList<>(pending); pending.clear(); }
                if (l.isEmpty()) return;
                JSONArray a = new JSONArray();
                for (Uri u : l) a.put(describeShared(u));
                send("appPhotos", a, "share");
            });
        }

        @JavascriptInterface
        public void findDay(String day) {
            bg.execute(() -> send("appDay", MainActivity.this.findDay(day), day));
        }
    }
}
