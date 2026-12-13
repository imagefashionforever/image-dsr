package com.imagefashion.dsr;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.google.firebase.messaging.FirebaseMessaging;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Image DSR app: opens the launcher page (GitHub Pages) in a WebView.
 *  - FLAG_SECURE: screenshots and screen recording of the app are blocked (black screen in recent apps too);
 *    the web app turns it off only for an Admin login (setSecure) and on again at logout
 *  - camera, GPS, file upload (photo / Excel), file download and share work like in Chrome
 *  - sale-report reminders come as normal phone notifications (Firebase, see PushService)
 */
public class MainActivity extends Activity {

    static final String START_URL = "https://imagefashionforever.github.io/image-dsr/";
    static final String UA_TAG = " ImageDSRApp/" + BuildConfig.VERSION_NAME;   // the web app checks this

    private static final int REQ_FILE = 11, REQ_CAMERA_PAGE = 12, REQ_CAMERA_FILE = 13, REQ_GEO = 14, REQ_NOTIF = 15, REQ_UNKNOWN = 16;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private WebChromeClient.FileChooserParams fileParams;
    private Uri cameraPhoto;
    private PermissionRequest pagePermission;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // No screenshots, no screen recording, hidden in the recent-apps preview
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#f5f3f8"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true);                 // target="_blank" links -> onCreateWindow -> outside browser
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setUserAgentString(s.getUserAgentString() + UA_TAG);
        s.setCacheMode(online() ? WebSettings.LOAD_DEFAULT : WebSettings.LOAD_CACHE_ELSE_NETWORK);   // no internet: the saved app pages open

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.addJavascriptInterface(new Bridge(), "DSRNative");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        if (saved != null) web.restoreState(saved);
        if (web.getUrl() == null) web.loadUrl(START_URL);

        PushService.ensureChannel(this);
        SaleSync.schedule(this);                 // entries still waiting on this phone (sent once there is internet)
        askNotificationPermission();
        refreshPushToken();
    }

    @SuppressWarnings("deprecation")
    boolean online() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.NetworkInfo n = cm == null ? null : cm.getActiveNetworkInfo();
            return n == null || n.isConnected();
        } catch (Exception e) { return true; }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumeUpdate();          // back from "Install unknown apps" (Android may have restarted the app): install the update
    }

    // ---------------------------------------------------------------------
    // App lock: the web app gets how long the app was in the background (minimised, screen off, another app) and
    // asks for MPIN / fingerprint / face after 10 seconds. Camera / file picker opened by the app itself do not count.
    // ---------------------------------------------------------------------
    private long stopAt = 0;
    private boolean ownLaunch = false;

    @Override
    public void startActivityForResult(Intent intent, int requestCode, Bundle options) {
        if (requestCode >= 0) ownLaunch = true;          // camera, file picker, "allow updates": the app comes back by itself
        super.startActivityForResult(intent, requestCode, options);
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopAt = ownLaunch || bioBusy ? 0 : System.currentTimeMillis();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ownLaunch = false;
        if (stopAt > 0 && web != null) {
            long away = System.currentTimeMillis() - stopAt;
            web.evaluateJavascript("window.dsrResume&&window.dsrResume(" + away + ")", null);
        }
        stopAt = 0;
    }

    // ---------------------------------------------------------------------
    // Fingerprint / face (Android 10 and newer): Android's own box. When it is OK the web app gets the MPIN that was
    // saved in this app (private to the app) at the last MPIN login, and logs in with it.
    // ---------------------------------------------------------------------
    private volatile boolean bioBusy = false;
    private volatile String bioRes = "";

    private android.content.SharedPreferences bioPrefs() { return getSharedPreferences("dsr_bio", MODE_PRIVATE); }

    @SuppressLint("NewApi")       // only reached on Android 10+ (checked first)
    boolean bioReady() {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            BiometricManager bm = getSystemService(BiometricManager.class);
            if (bm == null) return false;
            int r = Build.VERSION.SDK_INT >= 30 ? bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) : bm.canAuthenticate();
            return r == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Exception e) { return false; }
    }

    @SuppressLint("NewApi")
    void bioStart(String uid) {
        if (Build.VERSION.SDK_INT < 29 || bioBusy) return;
        final String pin = bioPrefs().getString("pin", ""), who = bioPrefs().getString("uid", "");
        if (pin.isEmpty() || !who.equalsIgnoreCase(uid == null ? "" : uid)) { bioRes = "err:Please log in with your MPIN once."; return; }
        bioBusy = true;
        bioRes = "";
        try {
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(this)
                    .setTitle("Unlock Image DSR")
                    .setSubtitle("Use your fingerprint or face")
                    .setConfirmationRequired(false)
                    .setNegativeButton("Use MPIN", getMainExecutor(), (d, w) -> { bioRes = "cancel"; bioBusy = false; });
            if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK);
            b.build().authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { bioRes = "ok:" + pin; bioBusy = false; }

                @Override
                public void onAuthenticationError(int code, CharSequence msg) {
                    // ("Use MPIN" is the negative button above: it does not come here)
                    boolean cancel = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                    bioRes = cancel ? "cancel" : "err:" + (msg == null ? "Fingerprint / face not available. Please use your MPIN." : msg + " Please use your MPIN.");
                    bioBusy = false;
                }
            });
        } catch (Exception e) {
            bioRes = "err:Fingerprint / face not available. Please use your MPIN.";
            bioBusy = false;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------
    // Notifications
    // ---------------------------------------------------------------------
    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    private void refreshPushToken() {
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(t -> {
                if (t.isSuccessful() && t.getResult() != null) PushService.saveToken(this, t.getResult());
            });
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------------
    // Links: our pages stay in the app, everything else opens outside (WhatsApp, maps, PDFs ...)
    // ---------------------------------------------------------------------
    static boolean ownPage(Uri u) {
        String scheme = u.getScheme(), host = u.getHost();
        if (scheme == null) return false;
        if (scheme.equals("about") || scheme.equals("blob") || scheme.equals("data")) return true;
        if (!scheme.equals("https") || host == null) return false;
        if (host.equals("script.google.com") || host.endsWith(".googleusercontent.com")) return true;
        String path = u.getPath() == null ? "" : u.getPath().toLowerCase();
        return host.equals("imagefashionforever.github.io") && !path.endsWith(".pdf") && !path.endsWith(".apk");
    }

    void openOutside(Uri u) {
        try {
            Intent i;
            if ("intent".equals(u.getScheme())) i = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME);
            else i = new Intent(Intent.ACTION_VIEW, u);
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            i.setComponent(null);
            i.setSelector(null);
            startActivity(i);
        } catch (Exception e) {
            toast("No app found to open this link.");
        }
    }

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (ownPage(u)) return false;
            openOutside(u);
            return true;
        }

        // the page is open (from the phone's copy or the internet): everything after it goes to the internet as usual
        @Override
        public void onPageFinished(WebView view, String url) {
            if (view.getSettings().getCacheMode() != WebSettings.LOAD_DEFAULT) view.getSettings().setCacheMode(WebSettings.LOAD_DEFAULT);
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
            if (!req.isForMainFrame()) return;
            // no internet: try the copy of the app saved on the phone once before the "No internet" page
            if (view.getSettings().getCacheMode() != WebSettings.LOAD_CACHE_ONLY && START_URL.equals(String.valueOf(req.getUrl()))) {
                view.getSettings().setCacheMode(WebSettings.LOAD_CACHE_ONLY);
                view.post(() -> view.loadUrl(START_URL));
                return;
            }
            String html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                    + "<body style='font-family:sans-serif;text-align:center;padding:60px 20px;color:#1f1a2b;background:#f5f3f8'>"
                    + "<h2 style='color:#9c1b74'>No internet</h2><p>Please check your mobile data / Wi-Fi.</p>"
                    + "<p><a href='" + START_URL + "' style='display:inline-block;padding:12px 28px;border-radius:10px;"
                    + "background:#9c1b74;color:#fff;text-decoration:none;font-weight:bold'>Try again</a></p></body></html>";
            view.loadDataWithBaseURL(null, html, "text/html", "UTF-8", START_URL);
        }
    }

    // ---------------------------------------------------------------------
    // Camera, location, file upload, new windows
    // ---------------------------------------------------------------------
    private boolean has(String perm) { return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED; }

    private class Chrome extends WebChromeClient {
        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
            if (has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                cb.invoke(origin, true, false);
                gpsHelp();                                  // allowed, but the phone's Location (GPS) is switched off?
                return;
            }
            geoCallback = cb;
            geoOrigin = origin;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_GEO);
        }

        @Override
        public void onPermissionRequest(final PermissionRequest r) {
            runOnUiThread(() -> {
                boolean wantsCamera = false;
                for (String res : r.getResources()) if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) wantsCamera = true;
                if (!wantsCamera) { r.deny(); return; }
                if (has(Manifest.permission.CAMERA)) { r.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE}); return; }
                pagePermission = r;
                getSharedPreferences("dsr", MODE_PRIVATE).edit().putBoolean("camAsked", true).apply();
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PAGE);
            });
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = cb;
            fileParams = params;
            if (params.isCaptureEnabled() && acceptsImage(params)) {
                if (has(Manifest.permission.CAMERA)) openCamera();
                else requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_FILE);
            } else {
                openPicker(params);
            }
            return true;
        }

        // target="_blank" / window.open: catch the address and open it outside the app
        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean userGesture, Message resultMsg) {
            WebView temp = new WebView(MainActivity.this);
            temp.setWebViewClient(new WebViewClient() {
                private boolean done;

                private void take(WebView v, Uri u) {
                    if (done || u == null || "about".equals(u.getScheme())) return;
                    done = true;
                    handleNewWindow(u);
                    v.stopLoading();
                    v.post(v::destroy);
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                    take(v, req.getUrl());
                    return true;
                }

                @Override
                public void onPageStarted(WebView v, String url, Bitmap favicon) {
                    if (url != null) take(v, Uri.parse(url));
                }
            });
            ((WebView.WebViewTransport) resultMsg.obj).setWebView(temp);
            resultMsg.sendToTarget();
            return true;
        }
    }

    private void handleNewWindow(Uri u) {
        String h = u.getHost();
        // the app's own address in a new window: just keep using this window
        if ("https".equals(u.getScheme()) && h != null && (h.equals("script.google.com") || h.endsWith(".googleusercontent.com"))) return;
        openOutside(u);
    }

    private static boolean acceptsImage(WebChromeClient.FileChooserParams p) {
        for (String t : p.getAcceptTypes()) if (t != null && t.startsWith("image")) return true;
        return false;
    }

    // ".xlsx" / "image/*" -> MIME types for the Android file picker
    private static String[] mimeTypes(WebChromeClient.FileChooserParams p) {
        List<String> out = new ArrayList<>();
        for (String raw : p.getAcceptTypes()) {
            if (raw == null) continue;
            for (String t : raw.split(",")) {
                t = t.trim().toLowerCase();
                if (t.isEmpty()) continue;
                if (t.equals(".xlsx")) out.add("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
                else if (t.equals(".xls")) out.add("application/vnd.ms-excel");
                else if (t.equals(".csv")) { out.add("text/csv"); out.add("text/comma-separated-values"); }
                else if (t.contains("/")) out.add(t);
            }
        }
        if (out.contains("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) out.add("application/octet-stream");  // some phones save Excel like this
        return out.toArray(new String[0]);
    }

    private void openPicker(WebChromeClient.FileChooserParams params) {
        String[] types = mimeTypes(params);
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        if (types.length == 1) i.setType(types[0]);
        else {
            i.setType("*/*");
            if (types.length > 1) i.putExtra(Intent.EXTRA_MIME_TYPES, types);
        }
        try {
            startActivityForResult(Intent.createChooser(i, "Choose file"), REQ_FILE);
        } catch (ActivityNotFoundException e) {
            finishFile(null);
            toast("No file manager found.");
        }
    }

    private void openCamera() {
        try {
            File dir = new File(getCacheDir(), "camera");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "photo_" + System.currentTimeMillis() + ".jpg");
            cameraPhoto = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, cameraPhoto);
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_FILE);
        } catch (Exception e) {
            cameraPhoto = null;
            if (fileParams != null) openPicker(fileParams); else finishFile(null);
        }
    }

    private void finishFile(Uri[] result) {
        if (fileCallback != null) fileCallback.onReceiveValue(result);
        fileCallback = null;
        fileParams = null;
        cameraPhoto = null;
    }

    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req == REQ_UNKNOWN) { resumeUpdate(); return; }
        if (req != REQ_FILE) return;
        if (code != RESULT_OK) { finishFile(null); return; }
        if (cameraPhoto != null) { finishFile(new Uri[]{cameraPhoto}); return; }
        Uri[] r = WebChromeClient.FileChooserParams.parseResult(code, data);
        if ((r == null || r.length == 0) && data != null && data.getData() != null) r = new Uri[]{data.getData()};
        finishFile(r);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        boolean ok = false;
        for (int r : res) if (r == PackageManager.PERMISSION_GRANTED) ok = true;
        if (req == REQ_GEO && geoCallback != null) {
            geoCallback.invoke(geoOrigin, ok, false);
            geoCallback = null;
            if (!ok) blockedHelp(Manifest.permission.ACCESS_FINE_LOCATION, "Location");
            else gpsHelp();
        } else if (req == REQ_CAMERA_PAGE && pagePermission != null) {
            if (ok) pagePermission.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pagePermission.deny();
            pagePermission = null;
            if (!ok) blockedHelp(Manifest.permission.CAMERA, "Camera");
        } else if (req == REQ_CAMERA_FILE) {
            if (ok) openCamera();
            else if (fileParams != null) openPicker(fileParams);
            else finishFile(null);
            if (!ok) blockedHelp(Manifest.permission.CAMERA, "Camera");
        }
    }

    // "Don't allow" was chosen before (or "Don't ask again"): Android no longer shows its Allow box, so the
    // app explains it once and opens its own page in phone Settings (Permissions > Camera / Location > Allow)
    private void blockedHelp(String perm, String what) {
        if (shouldShowRequestPermissionRationale(perm)) {      // just refused now, Android will ask again next time
            toast(what + " is needed for Image DSR. Tap Allow when asked.");
            return;
        }
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
            .setTitle(what + " is off for Image DSR")
            .setMessage("Tap \"Open Settings\" \u2192 Permissions \u2192 " + what + " \u2192 Allow, then come back to the app and try again.")
            .setPositiveButton("Open Settings", (d, w) -> openAppSettings())
            .setNegativeButton("Cancel", null)
            .show();
    }

    // ---------------------------------------------------------------------
    // Phone's Location (GPS) switched off: the permission alone is not enough - offer the phone's Location settings
    // ---------------------------------------------------------------------
    boolean locationOn() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return true;
            if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
            return lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception e) { return true; }
    }

    private long gpsAskedAt = 0;
    void gpsHelp() {
        if (locationOn() || isFinishing()) return;
        long now = System.currentTimeMillis();
        if (now - gpsAskedAt < 4000) return;               // one box, not two for the same try
        gpsAskedAt = now;
        new AlertDialog.Builder(this)
            .setTitle("Turn on Location")
            .setMessage("Image DSR needs your phone's Location (GPS). Tap \"Turn On\", switch on Location, then come back to the app and try again.")
            .setPositiveButton("Turn On", (d, w) -> openLocationSettings())
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void openLocationSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (ActivityNotFoundException e) { toast("Open phone Settings > Location and switch it on."); }
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (ActivityNotFoundException e) { toast("Open phone Settings > Apps > Image DSR > Permissions."); }
    }

    // ---------------------------------------------------------------------
    // Save / share files (Excel, DSR image)
    // ---------------------------------------------------------------------
    private static String safeName(String name) {
        String n = (name == null ? "" : name).replaceAll("[\\\\/:*?\"<>|\\n\\r]+", "_").trim();
        return n.isEmpty() ? "file" : n;
    }

    private static byte[] decode(String b64) {
        String s = b64 == null ? "" : b64;
        int comma = s.indexOf(',');
        if (s.startsWith("data:") && comma > 0) s = s.substring(comma + 1);
        return Base64.decode(s, Base64.DEFAULT);
    }

    void saveFile(String b64, String name, String mime) {
        String n = safeName(name);
        String m = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
        try {
            byte[] bytes = decode(b64);
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, n);
                v.put(MediaStore.MediaColumns.MIME_TYPE, m);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Image DSR");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new Exception("Could not save");
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new Exception("Could not save");
                    os.write(bytes);
                }
                toast("Saved in Downloads > Image DSR: " + n);
                openFile(uri, m);
            } else {
                File dir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Image DSR");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, n);
                try (FileOutputStream os = new FileOutputStream(f)) { os.write(bytes); }
                Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
                share(uri, m, n, "Save / send " + n);         // older Android: let the person keep it where he wants
            }
        } catch (Exception e) {
            toast("Could not save the file: " + e.getMessage());
        }
    }

    private void openFile(Uri uri, String mime) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignored) { }                 // no viewer installed: file is still in Downloads
    }

    void shareFile(String b64, String name, String mime, String text) {
        String n = safeName(name);
        try {
            File dir = new File(getCacheDir(), "share");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, n);
            try (FileOutputStream os = new FileOutputStream(f)) { os.write(decode(b64)); }
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            share(uri, mime == null || mime.isEmpty() ? "application/octet-stream" : mime, text, "Share " + n);
        } catch (Exception e) {
            toast("Could not share: " + e.getMessage());
        }
    }

    private void share(Uri uri, String mime, String text, String title) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_STREAM, uri);
        if (text != null && !text.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, text);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, title));
    }

    void toast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    // ---------------------------------------------------------------------
    // In-app update: "Update" downloads the new APK inside the app (progress bar) and opens Android's own
    // "Do you want to update this app?" box straight away - no Downloads, no file to find. Same signing key and a higher
    // version, so it installs over the old app (login / MPIN stay). Android never allows a fully silent install for an app
    // outside the Play Store: the user taps Update once in Android's box. First time only: "Allow from this source".
    // ---------------------------------------------------------------------
    static final String UPDATE_HOST = "imagefashionforever.github.io";
    private AlertDialog updDialog;
    private ProgressBar updBar;
    private TextView updTxt;

    private File updFile() { return new File(getExternalFilesDir(null), "image-dsr-update.apk"); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    void startUpdate(String url) {
        Uri u = Uri.parse(url == null ? "" : url);
        if (!"https".equals(u.getScheme()) || !UPDATE_HOST.equals(u.getHost()) || u.getPath() == null || !u.getPath().endsWith(".apk")) return;
        if (updDialog != null && updDialog.isShowing()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(8), dp(22), 0);
        updTxt = new TextView(this);
        updTxt.setText("Downloading the new version...");
        updBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        updBar.setMax(100);
        updBar.setIndeterminate(true);
        box.addView(updTxt);
        box.addView(updBar);
        updDialog = new AlertDialog.Builder(this).setTitle("Updating Image DSR").setView(box).setCancelable(false).show();
        final File f = updFile();
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setUseCaches(false);
                if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
                int len = c.getContentLength();
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                    byte[] b = new byte[65536];
                    int n, last = -1;
                    long got = 0;
                    while ((n = in.read(b)) > 0) {
                        out.write(b, 0, n);
                        got += n;
                        if (len > 0) {
                            int pc = (int) (got * 100 / len);
                            if (pc != last) {
                                last = pc;
                                final int q = pc;
                                runOnUiThread(() -> { if (updBar != null) { updBar.setIndeterminate(false); updBar.setProgress(q); updTxt.setText("Downloading the new version... " + q + "%"); } });
                            }
                        }
                    }
                }
                runOnUiThread(() -> {
                    closeUpd();
                    getSharedPreferences("dsr", MODE_PRIVATE).edit().putBoolean("updWait", true).apply();
                    installUpdate();
                });
            } catch (Exception e) {
                runOnUiThread(() -> { closeUpd(); toast("Download failed. Please check the internet and tap Update again."); });
            }
        }).start();
    }

    private void closeUpd() {
        try { if (updDialog != null) updDialog.dismiss(); } catch (Exception ignored) { }
        updDialog = null; updBar = null; updTxt = null;
    }

    // the downloaded APK is a newer version of this app (not a half file, not the same version)
    @SuppressWarnings("deprecation")
    private boolean updReady() {
        File f = updFile();
        if (!f.exists() || f.length() < 100000) return false;
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageArchiveInfo(f.getPath(), 0);
            if (pi == null || !getPackageName().equals(pi.packageName)) return false;
            long v = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return v > BuildConfig.VERSION_CODE;
        } catch (Exception e) { return false; }
    }

    void installUpdate() {
        if (!updReady()) { getSharedPreferences("dsr", MODE_PRIVATE).edit().putBoolean("updWait", false).apply(); return; }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            if (isFinishing()) return;
            new AlertDialog.Builder(this)
                .setTitle("Allow app updates (one time)")
                .setMessage("Tap \"Open Settings\", switch on \"Allow from this source\" for Image DSR, then come back. The update then opens by itself.")
                .setPositiveButton("Open Settings", (d, w) -> {
                    try { startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())), REQ_UNKNOWN); }
                    catch (Exception e) { openAppSettings(); }
                })
                .setNegativeButton("Later", (d, w) -> getSharedPreferences("dsr", MODE_PRIVATE).edit().putBoolean("updWait", false).apply())
                .show();
            return;
        }
        getSharedPreferences("dsr", MODE_PRIVATE).edit().putBoolean("updWait", false).apply();
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", updFile());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) { toast("Could not open the installer. Please try Update again."); }
    }

    private void resumeUpdate() {
        if (!getSharedPreferences("dsr", MODE_PRIVATE).getBoolean("updWait", false)) {
            File f = updFile();
            if (f.exists() && !updReady()) f.delete();        // already installed: the old download is removed
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) return;   // still not allowed
        installUpdate();
    }

    // ---------------------------------------------------------------------
    // window.DSRNative.* for the web app (only small, safe actions)
    // ---------------------------------------------------------------------
    private class Bridge {
        @JavascriptInterface
        public String getPushToken() {
            String t = PushService.token(MainActivity.this);
            if (t.isEmpty()) runOnUiThread(MainActivity.this::refreshPushToken);
            return t;
        }

        @JavascriptInterface
        public String appVersion() { return BuildConfig.VERSION_NAME; }

        // launcher "Update" button: download the APK in the app and open Android's update box (only from our website)
        @JavascriptInterface
        public void installUpdate(String url) { runOnUiThread(() -> startUpdate(url)); }

        // the web app could not get the location: "1" = phone Location is on; "0" = off (the Turn On box is shown)
        @JavascriptInterface
        public String gpsHelp() {
            if (locationOn()) return "1";
            runOnUiThread(MainActivity.this::gpsHelp);
            return "0";
        }

        // "Open Settings" button of the web app's camera / location help: this app's page in phone Settings
        @JavascriptInterface
        public void openAppSettings() { runOnUiThread(MainActivity.this::openAppSettings); }

        // "granted" / "blocked" (asked before, Android will not ask again) / "ask"
        @JavascriptInterface
        public String cameraState() {
            if (has(Manifest.permission.CAMERA)) return "granted";
            return getSharedPreferences("dsr", MODE_PRIVATE).getBoolean("camAsked", false) && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) ? "blocked" : "ask";
        }

        // "1" = block screenshots (default, login screen, everybody), "0" = allow (Admin login only)
        @JavascriptInterface
        public void setSecure(String on) {
            final boolean block = !"0".equals(on);
            runOnUiThread(() -> {
                if (block) getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            });
        }

        @JavascriptInterface
        public void saveFile(String b64, String name, String mime) {
            if (b64 == null || b64.length() > 40_000_000) { toast("File is too large."); return; }
            runOnUiThread(() -> MainActivity.this.saveFile(b64, name, mime));
        }

        @JavascriptInterface
        public void shareFile(String b64, String name, String mime, String text) {
            if (b64 == null || b64.length() > 40_000_000) { toast("File is too large."); return; }
            runOnUiThread(() -> MainActivity.this.shareFile(b64, name, mime, text));
        }

        // ---- sale entries made without internet (SaleSync sends them, also when the app is closed) ----
        @JavascriptInterface
        public String queueSale(String id, String entryJson, String label, String uid) {
            return SaleSync.add(MainActivity.this, id, entryJson, label, uid) ? "1" : "0";
        }

        // ---- fingerprint / face ----
        @JavascriptInterface
        public String bioAvailable(String uid) {
            String who = bioPrefs().getString("uid", "");
            return bioReady() && !bioPrefs().getString("pin", "").isEmpty() && who.equalsIgnoreCase(uid == null ? "" : uid) ? "1" : "0";
        }

        @JavascriptInterface
        public String bioStart(String uid) {
            if (!bioReady()) return "0";
            bioRes = "";
            runOnUiThread(() -> MainActivity.this.bioStart(uid));
            return "1";
        }

        // "" = still open; "ok:<mpin>" / "cancel" / "err:<message>" (given once)
        @JavascriptInterface
        public String bioResult() {
            if (bioBusy) return "";
            String r = bioRes;
            bioRes = "";
            return r == null || r.isEmpty() ? "" : r;
        }

        @JavascriptInterface
        public void bioSave(String uid, String pin) {
            if (uid == null || uid.isEmpty() || pin == null || !pin.matches("\\d{4}")) return;
            bioPrefs().edit().putString("uid", uid).putString("pin", pin).apply();
        }

        @JavascriptInterface
        public void bioClear() { bioPrefs().edit().clear().apply(); }

        @JavascriptInterface
        public String queuePending() { return SaleSync.pending(MainActivity.this); }

        @JavascriptInterface
        public void queueDone(String id) { if (id != null) SaleSync.done(MainActivity.this, id); }

        @JavascriptInterface
        public String setSyncKey(String key, String api, String uid) { return SaleSync.setKey(MainActivity.this, key, api, uid) ? "1" : "0"; }

        @JavascriptInterface
        public void openUrl(String url) {
            if (url == null) return;
            Uri u = Uri.parse(url);
            String sc = u.getScheme();
            if ("https".equals(sc) || "http".equals(sc) || "whatsapp".equals(sc) || "tel".equals(sc) || "mailto".equals(sc)) {
                runOnUiThread(() -> openOutside(u));
            }
        }
    }
}
