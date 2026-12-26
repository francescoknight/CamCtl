package com.example.camctl;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Aggiornamenti dalle release pubbliche di GitHub. Android accetta solo APK firmati con la stessa chiave. */
final class Updater {
    static final String REPO = "francescoknight/CamCtl";
    private static final String ASSET = "CamCtl.apk";

    interface Progress { void onPercent(int percent); }

    static final class Release { String version, notes, url; }

    private Updater() {}

    static String currentVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Restituisce null se non c'e' una versione piu' recente. */
    static Release check(Context c) throws IOException {
        HttpURLConnection h = open("https://api.github.com/repos/" + REPO + "/releases/latest");
        h.setRequestProperty("Accept", "application/vnd.github+json");
        try {
            if (h.getResponseCode() == 404) return null;
            if (h.getResponseCode() != 200) throw new IOException("GitHub ha risposto " + h.getResponseCode());
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (InputStream in = h.getInputStream()) { copy(in, b, 0, null); }
            JSONObject j = new JSONObject(b.toString("UTF-8"));
            Release r = new Release();
            r.version = j.getString("tag_name").replaceFirst("^v", "");
            r.notes = j.isNull("body") ? "" : j.optString("body").trim();
            if (compare(r.version, currentVersion(c)) <= 0) return null;
            JSONArray assets = j.getJSONArray("assets");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (ASSET.equals(a.getString("name"))) r.url = a.getString("browser_download_url");
            }
            return r.url == null ? null : r;
        } catch (JSONException e) {
            throw new IOException("risposta di GitHub non valida", e);
        } finally { h.disconnect(); }
    }

    static int compare(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int d = Integer.compare(part(x, i), part(y, i));
            if (d != 0) return d;
        }
        return 0;
    }

    private static int part(String[] p, int i) {
        try { return i < p.length ? Integer.parseInt(p[i]) : 0; } catch (NumberFormatException e) { return 0; }
    }

    static File download(Context c, Release r, Progress progress) throws IOException {
        File f = new File(c.getCacheDir(), "update.apk");
        HttpURLConnection h = open(r.url);
        try {
            if (h.getResponseCode() != 200) throw new IOException("download non riuscito (" + h.getResponseCode() + ")");
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(f)) {
                copy(in, out, h.getContentLengthLong(), progress);
            }
        } finally { h.disconnect(); }
        PackageInfo p = c.getPackageManager().getPackageArchiveInfo(f.getPath(), 0);
        if (p == null || !c.getPackageName().equals(p.packageName)) {
            f.delete();
            throw new IOException("il file scaricato non è valido");
        }
        return f;
    }

    static void install(Context c, File apk) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("CamCtl", 0, apk.length())) {
                copy(in, out, 0, null);
                s.fsync(out);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            s.commit(PendingIntent.getBroadcast(c, id, new Intent(c, Receiver.class), flags).getIntentSender());
        } finally { apk.delete(); }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(20000);
        h.setRequestProperty("User-Agent", "CamCtl");
        return h;
    }

    private static void copy(InputStream in, OutputStream out, long total, Progress p) throws IOException {
        byte[] b = new byte[16384];
        long done = 0;
        int n;
        while ((n = in.read(b)) > 0) {
            out.write(b, 0, n);
            done += n;
            if (p != null && total > 0) p.onPercent((int) (done * 100 / total));
        }
    }

    /** Riceve l'esito dal sistema e apre la conferma di installazione. */
    public static final class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } else if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                Toast.makeText(c, "Aggiornamento non riuscito: " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), Toast.LENGTH_LONG).show();
            }
        }
    }
}
