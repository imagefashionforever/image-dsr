package com.imagefashion.dsr;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

/**
 * Sale entries made without internet: the web app gives each one to the Android app too (queueSale).
 * Android (WorkManager) runs this as soon as the phone has internet - also when the app is closed, swiped away
 * or the phone was restarted - and sends it to the server (submitSaleQ with the sync key from the last login).
 * The salesman gets a notification "Sale entry sent". The same entry id goes with the web app's own copy,
 * so the server saves it only once whichever sends first.
 */
public class SaleSync extends Worker {

    private static final String PREFS = "dsr_sync", WORK = "dsr-sale-sync";
    // the app's server address (the /exec link); the web app sends the current one with setSyncKey
    static final String DEFAULT_API = "https://script.google.com/macros/s/AKfycbzPmnCgugVUtT0TlRGaT_A9yEuz4H2claaL_iFXx-XmUjPmNkwRomZ031KHk3tKIFtb-g/exec";
    private static final Object LOCK = new Object();

    public SaleSync(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    private static JSONObject items(Context c) {
        try { return new JSONObject(prefs(c).getString("items", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    private static void saveItems(Context c, JSONObject o) { prefs(c).edit().putString("items", o.toString()).commit(); }

    // ---- called by the web app (MainActivity.Bridge) ----
    static boolean add(Context c, String id, String entryJson, String label, String uid) {
        if (id == null || !id.matches("[a-z0-9]{6,20}") || entryJson == null || entryJson.length() > 200000) return false;
        try {
            JSONObject d = new JSONObject(entryJson);
            d.put("qid", id);
            synchronized (LOCK) {
                JSONObject o = items(c);
                o.put(id, new JSONObject().put("d", d).put("label", label == null ? "" : label).put("at", System.currentTimeMillis())
                        .put("uid", uid == null ? "" : uid));
                saveItems(c, o);
            }
            schedule(c);
            return true;
        } catch (Exception e) { return false; }
    }

    static void done(Context c, String id) {
        synchronized (LOCK) { JSONObject o = items(c); o.remove(id); saveItems(c, o); }
    }

    static String pending(Context c) {
        StringBuilder b = new StringBuilder();
        synchronized (LOCK) {
            Iterator<String> k = items(c).keys();
            while (k.hasNext()) { if (b.length() > 0) b.append(','); b.append(k.next()); }
        }
        return b.length() == 0 ? "," : b.toString();           // "," = nothing pending (an empty answer means "old app")
    }

    static boolean setKey(Context c, String key, String api, String uid) {
        if (key == null || !key.startsWith("q1.") || key.length() > 400) return false;
        String a = DEFAULT_API;
        try {
            Uri u = Uri.parse(api == null ? "" : api);
            if ("https".equals(u.getScheme()) && "script.google.com".equals(u.getHost()) && u.getPath() != null && u.getPath().endsWith("/exec")) a = api;
        } catch (Exception ignored) { }
        prefs(c).edit().putString("key", key).putString("api", a).putString("uid", uid == null ? "" : uid).putBoolean("keyAsked", false).apply();
        if (items(c).length() > 0) schedule(c);                // entries that waited for a login go now
        return true;
    }

    // runs once the phone has internet; on a failure Android tries again later by itself (30 s, 1 min, 2 min ...)
    static void schedule(Context c) {
        try {
            OneTimeWorkRequest w = new OneTimeWorkRequest.Builder(SaleSync.class)
                    .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build();
            WorkManager.getInstance(c).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, w);
        } catch (Exception ignored) { }
    }

    @NonNull
    @Override
    public Result doWork() {
        Context c = getApplicationContext();
        JSONObject all;
        synchronized (LOCK) { all = items(c); }
        if (all.length() == 0) return Result.success();
        String key = prefs(c).getString("key", ""), api = prefs(c).getString("api", DEFAULT_API);
        if (key.isEmpty()) { askLogin(c); return Result.success(); }       // sent after the next login (setKey)

        int sent = 0;
        StringBuilder sentTxt = new StringBuilder();
        Iterator<String> ids = all.keys();
        while (ids.hasNext()) {
            String id = ids.next();
            JSONObject it = all.optJSONObject(id);
            if (it == null) { done(c, id); continue; }
            String label = it.optString("label", "");
            String who = it.optString("uid", ""), keyUid = prefs(c).getString("uid", "");
            if (!who.isEmpty() && !keyUid.isEmpty() && !who.equalsIgnoreCase(keyUid)) { askLogin(c); continue; }   // made by another login on this phone
            String answer;
            try {
                JSONObject body = new JSONObject().put("fn", "submitSaleQ").put("args", new JSONArray().put(key).put(it.optJSONObject("d")));
                answer = post(api, body.toString());
            } catch (Exception e) {
                return Result.retry();                          // no internet after all / Google busy: again a little later
            }
            JSONObject r;
            try { r = new JSONObject(answer); } catch (Exception e) { return Result.retry(); }
            if (r.has("err")) {
                String err = r.optString("err", "");
                if (err.startsWith("SYNCKEY")) { askLogin(c); break; }     // key too old / user changed: kept, sent after a login
                if (err.matches("(?is).*(busy|try again|timed out|service|too many).*")) return Result.retry();
                done(c, id);                                    // refused by the server (window closed, wrong store ...): tell him
                PushService.show(c, "Sale entry NOT saved", label + "\n" + err.replaceAll("^[A-Z_]{4,}:\\s*", "") + "\nPlease open Image DSR and enter it again.", "dsr-sync-" + id);
                continue;
            }
            done(c, id);
            sent++;
            if (sentTxt.length() > 0) sentTxt.append('\n');
            sentTxt.append(label);
        }
        if (sent > 0) PushService.show(c, "Sale entr" + (sent > 1 ? "ies" : "y") + " sent ✔",
                sentTxt + "\n(made without internet, now saved)", "dsr-sync-ok");
        return Result.success();
    }

    private static void askLogin(Context c) {
        if (prefs(c).getBoolean("keyAsked", false)) return;
        prefs(c).edit().putBoolean("keyAsked", true).apply();
        PushService.show(c, "Sale entry waiting", "Please open Image DSR and log in once: your sale entry made without internet will then be sent.", "dsr-sync-login");
    }

    // POST to the /exec link. Google answers with a redirect to the result: that is read with a GET.
    private static String post(String api, String json) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(api).openConnection();
        h.setInstanceFollowRedirects(false);
        h.setConnectTimeout(20000);
        h.setReadTimeout(60000);
        h.setDoOutput(true);
        h.setRequestMethod("POST");
        h.setRequestProperty("Content-Type", "text/plain;charset=utf-8");
        try (OutputStream os = h.getOutputStream()) { os.write(json.getBytes(StandardCharsets.UTF_8)); }
        int code = h.getResponseCode();
        for (int hop = 0; hop < 4 && code >= 300 && code < 400; hop++) {
            String loc = h.getHeaderField("Location");
            h.disconnect();
            if (loc == null) throw new Exception("redirect without address");
            h = (HttpURLConnection) new URL(new URL(api), loc).openConnection();
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(20000);
            h.setReadTimeout(60000);
            code = h.getResponseCode();
        }
        if (code != 200) { h.disconnect(); throw new Exception("HTTP " + code); }
        try (InputStream in = h.getInputStream(); ByteArrayOutputStream b = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            String s = b.toString("UTF-8");
            if (!s.trim().startsWith("{")) throw new Exception("not an answer");    // a Google error / sign-in page
            return s;
        } finally { h.disconnect(); }
    }
}
