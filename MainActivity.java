package com.example.camctl;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements SurfaceHolder.Callback, VideoPlayer.Listener, Talker.Listener {
    private static final int GREEN = 0xFF66BB6A, AMBER = 0xFFFFB74D, RED = 0xFFEF5350, GREY = 0xFFB0B0B0;
    private static final int WIFI_CHECK_MS = 180000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService commands = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final ExecutorService updates = Executors.newSingleThreadExecutor();
    private final StringBuilder logBuf = new StringBuilder();
    private final Object findLock = new Object();

    private SharedPreferences prefs;
    private WifiManager.MulticastLock multicast;
    private volatile String camIp;
    private volatile CameraClient.Found lastFound;
    private volatile boolean destroyed, wifiCheckRunning;
    private VideoPlayer player;
    private SurfaceHolder holder;

    private FrameLayout videoBox;
    private ScrollView controls;
    private LinearLayout advanced;
    private SurfaceView surface;
    private Button btnRecord, btnDuration, btnListen, btnTalk;
    private TextView status, netInfo, apInfo, sdInfo, tvLog;
    private Switch swMotion, swNoise, swSafety, swAudio, swHd, swNight, swWdr, swLoop;
    private boolean recording, listening;
    private Talker talker;
    private Updater.Release pendingUpdate;
    private volatile boolean playing;
    private EditText etIp, etCode, etFields;

    // ---------------- Ciclo di vita ----------------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("camctl", MODE_PRIVATE);
        prefs.edit().remove("wifi_pwd").remove("wifi_ssid").apply();
        multicast = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createMulticastLock("camctl");
        multicast.setReferenceCounted(false);
        buildUi();
        layoutFor(getResources().getConfiguration());
        checkUpdate(false);
    }

    @Override protected void onResume() {
        super.onResume();
        Updater.Release r = pendingUpdate;
        if (r != null && getPackageManager().canRequestPackageInstalls()) { pendingUpdate = null; startUpdate(r); }
    }

    @Override protected void onStart() { super.onStart(); multicast.acquire(); }
    @Override protected void onStop() { stopTalking(); multicast.release(); super.onStop(); }

    @Override protected void onDestroy() {
        destroyed = true;
        commands.shutdownNow();
        network.shutdownNow();
        updates.shutdownNow();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); layoutFor(c); }

    private void layoutFor(Configuration c) {
        boolean land = c.orientation == Configuration.ORIENTATION_LANDSCAPE;
        controls.setVisibility(land ? View.GONE : View.VISIBLE);
        status.setVisibility(land ? View.GONE : View.VISIBLE);
        int h = land ? -1 : Math.round(c.screenWidthDp * 9f / 16f * getResources().getDisplayMetrics().density);
        videoBox.setLayoutParams(new LinearLayout.LayoutParams(-1, h));
        getWindow().getDecorView().setSystemUiVisibility(land ? View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : 0);
    }

    // ---------------- Video ----------------

    @Override public void surfaceCreated(SurfaceHolder h) { holder = h; startPlayer(); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
    @Override public void surfaceDestroyed(SurfaceHolder h) { stopPlayer(); holder = null; }

    private void startPlayer() {
        if (holder == null) return;
        player = new VideoPlayer(getApplicationContext(), holder.getSurface(), swHd.isChecked(), this);
        updateListening();
        player.start();
    }

    private void stopPlayer() {
        if (player != null) player.shutdown();
        player = null;
    }

    @Override public CameraClient.Found locate(boolean afterFailure) {
        CameraClient.Found r = findCamera();
        if (r == null) {
            setStatus(RED, "Camera non trovata, riprovo…");
            return null;
        }
        setStatus(AMBER, "Collegamento a " + r.ip + "…");
        refreshState();
        return r;
    }

    @Override public void onPlaying(boolean on) {
        playing = on;
        if (on) setStatus(GREEN, "In diretta · " + camIp);
        else setStatus(AMBER, "Video interrotto, mi ricollego…");
    }

    @Override public void onLog(String s) { log(s); }

    @Override public void onRecording(final int s) {
        ui.post(() -> { if (recording) btnRecord.setText(String.format(java.util.Locale.ROOT, "■ Ferma  %02d:%02d", s / 60, s % 60)); });
    }

    @Override public void onRecorded(final String error) {
        log(error == null ? "Video salvato in Movies/CamCtl" : "Registrazione: " + error);
        ui.post(() -> {
            showRecording(false);
            toast(error == null ? "Video salvato in Movies/CamCtl" : "Video non salvato: " + error);
        });
    }

    private void toggleRecording() {
        if (!recording && (player == null || !playing)) { toast("Il video non è attivo"); return; }
        if (recording) { btnRecord.setText("Salvo…"); btnRecord.setEnabled(false); }
        else { showRecording(true); btnRecord.setText("Avvio…"); }
        if (player != null) player.setRecording(!btnRecord.getText().toString().equals("Salvo…"));
    }

    private void showRecording(boolean on) {
        recording = on;
        btnRecord.setEnabled(true);
        btnRecord.setTextColor(on ? RED : Color.WHITE);
        if (!on) btnRecord.setText("● Registra");
    }

    private void takePhoto() {
        if (!playing || holder == null) { toast("Il video non è attivo"); return; }
        final Bitmap b = swHd.isChecked() ? Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
                : Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
        PixelCopy.request(surface, b, res -> {
            if (res != PixelCopy.SUCCESS) { toast("Foto non riuscita, riprova"); return; }
            if (!destroyed) network.execute(() -> savePhoto(b));
        }, ui);
    }

    private void savePhoto(Bitmap b) {
        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, Recorder.fileName(".jpg"));
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CamCtl");
        Uri u = null;
        try {
            u = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("archivio non disponibile");
            try (OutputStream o = cr.openOutputStream(u)) {
                if (!b.compress(Bitmap.CompressFormat.JPEG, 95, o)) throw new IOException("scrittura non riuscita");
            }
            log("Foto salvata in Pictures/CamCtl");
            ui.post(() -> toast("Foto salvata in Pictures/CamCtl"));
        } catch (IOException e) {
            if (u != null) cr.delete(u, null, null);
            log("Foto: " + e.getMessage());
            ui.post(() -> toast("Foto non salvata"));
        }
    }

    // ---------------- Audio a due vie ----------------

    private void toggleListening() {
        listening = !listening;
        btnListen.setText(listening ? "Audio: acceso" : "Audio: spento");
        btnListen.setTextColor(listening ? GREEN : Color.WHITE);
        updateListening();
    }

    /** Mentre si parla l'ascolto si interrompe, altrimenti la voce tornerebbe indietro dal microfono della camera. */
    private void updateListening() {
        if (player != null) player.setListening(listening && talker == null);
    }

    private boolean onTalkTouch(View v, MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            v.setPressed(true);
            v.getParent().requestDisallowInterceptTouchEvent(true);
            startTalking();
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            v.setPressed(false);
            stopTalking();
        }
        return true;
    }

    private void startTalking() {
        if (talker != null) return;
        if (camIp == null) { toast("Prima serve trovare la camera"); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        talker = new Talker(camIp, this);
        updateListening();
        btnTalk.setText("Collego…");
        talker.start();
    }

    private void stopTalking() {
        final Talker t = talker;
        if (t == null) return;
        t.finish();
        btnTalk.setText("Chiudo…");
        ui.postDelayed(t::abort, 3000);
    }

    @Override public void onTalkReady() {
        ui.post(() -> { if (talker != null && btnTalk.isPressed()) { btnTalk.setText("Parla ora"); btnTalk.setTextColor(RED); } });
    }

    @Override public void onTalkEnded(final Talker t, final String error) {
        log(error == null ? "Voce inviata" : "Voce: " + error);
        ui.post(() -> {
            if (talker != t) return;
            talker = null;
            btnTalk.setText("Tieni premuto per parlare");
            btnTalk.setTextColor(Color.WHITE);
            if (error != null) toast("Voce non inviata: " + error);
            ui.postDelayed(this::updateListening, 500);
        });
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] res) {
        if (res.length == 0) return;
        toast(res[0] == PackageManager.PERMISSION_GRANTED ? "Ora tieni premuto e parla"
                : "Per parlare consenti il microfono a CamCtl nelle impostazioni di Android");
    }

    // ---------------- Camera ----------------

    private CameraClient.Found findCamera() {
        synchronized (findLock) {
            CameraClient.Found r = CameraClient.find(prefs.getString("cam_uid", null), prefs.getString("cam_ip", null));
            if (r != null) useCamera(r);
            showNetwork(r);
            return r;
        }
    }

    private void useCamera(CameraClient.Found r) {
        if (!r.ip.equals(camIp)) log("Camera trovata: " + r.ip);
        if (r.user == null) {
            r.user = prefs.getString("cam_user", null);
            r.password = prefs.getString("cam_pass", null);
        }
        camIp = r.ip;
        lastFound = r;
        prefs.edit().putString("cam_ip", r.ip).putString("cam_uid", r.uid)
                .putString("cam_user", r.user).putString("cam_pass", r.password).apply();
    }

    private void showNetwork(final CameraClient.Found r) {
        ui.post(() -> {
            if (r == null) {
                netInfo.setText("La camera non risponde sulla rete del telefono.\nControlla che sia accesa e che il telefono sia sulla stessa rete della camera (se è sulla rete ospiti, collega il telefono a quella).\nSe conosci il suo indirizzo, scrivilo in «Indirizzo manuale» e premi Connetti.");
                return;
            }
            StringBuilder s = new StringBuilder("Collegamento in uso: ");
            s.append(r.viaWifi == null ? "sconosciuto" : r.viaWifi ? "Wi-Fi" : "cavo di rete");
            s.append("\nIndirizzo: ").append(r.ip);
            if (r.viaWifi != null) {
                s.append("\nWi-Fi memorizzato nella camera: ");
                if (!r.wifiIp.isEmpty()) s.append("collegato").append(r.ssid.isEmpty() ? "" : " a " + r.ssid).append(" (").append(r.wifiIp).append(")");
                else if (!r.ssid.isEmpty()) s.append(r.ssid).append(" (non collegato)");
                else s.append("nessuno");
            }
            netInfo.setText(s);
            etIp.setText(r.ip);
        });
    }

    private void refreshState() {
        run(() -> {
            CameraClient.Frame a = CameraClient.command(camIp, 5000, "4016");
            CameraClient.Frame b = CameraClient.command(camIp, 5000, "4008");
            CameraClient.Frame sd = CameraClient.command(camIp, 5000, "4036");
            ui.post(() -> {
                if (a != null) {
                    setSwitch(swMotion, "1".equals(a.get("Motion")));
                    setSwitch(swSafety, "1".equals(a.get("AllSafety")));
                    setSwitch(swNoise, "1".equals(a.get("Noise")));
                    setSwitch(swNight, "1".equals(a.get("Night")));
                    setSwitch(swWdr, "1".equals(a.get("WDR")));
                    setSwitch(swLoop, "1".equals(a.get("LoopVideo")));
                    btnDuration.setText(a.get("RecordDuration") + " s");
                    String apS = a.get("apSsid");
                    if (apS == null) apS = a.get("ApSsid");
                    String apP = a.get("apPsw");
                    if (apP == null) apP = a.get("ApPsw");
                    if (apS != null && !apS.isEmpty()) {
                        apInfo.setText("Hotspot della camera: " + apS + "\nPassword hotspot: " + (apP == null ? "" : apP));
                        apInfo.setVisibility(View.VISIBLE);
                    } else {
                        apInfo.setVisibility(View.GONE);
                    }
                    log("4016: " + a.toString());
                }
                if (b != null) setSwitch(swAudio, "1".equals(b.get("RtspAudioSwitch")));
                sdInfo.setText(sdText(sd));
            });
        }, null);
    }

    private static String sdText(CameraClient.Frame f) {
        try {
            if (f != null && f.ok()) return String.format(java.util.Locale.ITALY, "Scheda SD: %.1f GB liberi su %.1f",
                    Integer.parseInt(f.get("FreeSize")) / 1024f, Integer.parseInt(f.get("TotalSize")) / 1024f);
        } catch (NumberFormatException e) { }
        return "Scheda SD: non rilevata";
    }

    private interface Job { void run() throws IOException; }

    private void run(final Job job, final Runnable onError) {
        if (destroyed) return;
        commands.execute(() -> {
            try {
                if (camIp == null) throw new IOException("camera non ancora trovata");
                job.run();
            } catch (IOException e) {
                log("Errore: " + e.getMessage());
                if (onError != null) ui.post(onError);
            }
        });
    }

    /**
     * onFail viene eseguito sul thread della UI se la camera non conferma. Con key != null rilegge lo stato (4016):
     * la camera risponde Ret=1 anche quando ignora il comando.
     */
    private void send(final String label, final Runnable onFail, final String key, final String value, final String code, final String[]... fields) {
        final Runnable fail = () -> {
            toast(label + ": non riuscito");
            if (onFail != null) onFail.run();
        };
        run(() -> {
            CameraClient.Frame r = CameraClient.command(camIp, 5000, code, fields);
            log(label + " → " + (r == null ? "nessuna risposta" : r.ok() ? "ok" : r.toString()));
            boolean done = r != null && r.ok();
            if (done && key != null) {
                try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                CameraClient.Frame a = CameraClient.command(camIp, 5000, "4016");
                done = a != null && value.equals(a.get(key));
                if (!done) log(label + ": valore non cambiato");
            }
            if (!done) ui.post(fail);
            else ui.post(() -> toast(label + ": fatto"));
        }, fail);
    }

    // ---------------- Wi-Fi ----------------

    private void wifiStart() {
        if (camIp == null) { toast("Prima serve trovare la camera"); return; }
        final AlertDialog wait = new AlertDialog.Builder(this).setTitle("Configura Wi-Fi")
                .setMessage("La camera sta cercando le reti vicine…").setNegativeButton("Annulla", null).show();
        run(() -> {
            final List<CameraClient.WifiNet> nets = CameraClient.wifiList(camIp);
            ui.post(() -> { if (wait.isShowing()) { wait.dismiss(); wifiPick(nets); } });
        }, () -> { if (wait.isShowing()) { wait.dismiss(); wifiPick(new ArrayList<>()); } });
    }

    private void wifiPick(final List<CameraClient.WifiNet> nets) {
        final String[] items = new String[nets.size() + 1];
        for (int i = 0; i < nets.size(); i++) items[i] = nets.get(i).ssid + "   (segnale " + nets.get(i).signal + "%)";
        items[nets.size()] = "Altra rete…";
        new AlertDialog.Builder(this).setTitle(nets.isEmpty() ? "Nessuna rete ricevuta" : "Scegli la rete")
                .setItems(items, (d, i) -> wifiPassword(i < nets.size() ? nets.get(i).ssid : null))
                .setNegativeButton("Annulla", null).show();
    }

    private void wifiPassword(final String ssid) {
        LinearLayout box = column();
        box.setPadding(dp(24), dp(8), dp(24), 0);
        final EditText name = edit("Nome della rete", "");
        if (ssid == null) box.addView(name);
        final EditText pwd = edit("Password", "");
        final int hidden = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        pwd.setInputType(hidden);
        box.addView(pwd);
        CheckBox show = new CheckBox(this);
        show.setText("Mostra password");
        show.setOnCheckedChangeListener((v, on) -> {
            pwd.setInputType(on ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : hidden);
            pwd.setSelection(pwd.length());
        });
        box.addView(show);
        box.addView(text("Lascia il cavo inserito: ti dirò io quando staccarlo. La password viene inviata alla camera e non resta salvata nell'app.", 13, GREY));
        new AlertDialog.Builder(this).setTitle(ssid == null ? "Altra rete" : ssid).setView(box)
                .setPositiveButton("Invia alla camera", (d, w) -> {
                    String n = ssid == null ? name.getText().toString() : ssid, p = pwd.getText().toString();
                    if (n.isEmpty()) { toast("Manca il nome della rete"); return; }
                    if (!p.isEmpty() && p.length() < 8) { toast("La password Wi-Fi ha almeno 8 caratteri"); return; }
                    wifiSend(n, p);
                })
                .setNegativeButton("Annulla", null).show();
    }

    private void wifiSend(final String ssid, final String pwd) {
        final AlertDialog d = new AlertDialog.Builder(this).setTitle("Configura Wi-Fi")
                .setMessage("Invio i dati alla camera…\n\nRete: " + ssid + "\nPassword: " + pwd).setCancelable(false).show();
        run(() -> {
            CameraClient.Frame r = CameraClient.setWifi(camIp, ssid, pwd);
            String reply = r == null ? "nessuna risposta" : r.toString();
            log("Wi-Fi 5069 → " + reply);
            if (r == null || !r.ok()) {
                r = CameraClient.setWifiOld(camIp, ssid, pwd);
                String old = r == null ? "nessuna risposta" : r.toString();
                log("Wi-Fi 5010 → " + old);
                if (r != null) reply += "\n5010 → " + old;
            }
            final CameraClient.Frame res = r;
            final String details = "Rete: " + ssid + "\nPassword: " + pwd + "\n\nRisposta della camera: " + reply;
            ui.post(() -> {
                d.dismiss();
                if (res == null) message("Nessuna risposta dalla camera", "La camera non ha confermato di aver ricevuto i dati Wi-Fi.\n\n" + details + "\n\nLascia il cavo inserito e riprova.");
                else if (!res.ok()) message("Impostazione rifiutata", "La camera ha rifiutato i dati Wi-Fi: non è cambiato nulla, lascia il cavo inserito.\n\n" + details);
                else wifiUnplug(ssid, pwd, details);
            });
        }, () -> { d.dismiss(); message("Invio non riuscito", "Non riesco a parlare con la camera. Lascia il cavo inserito e riprova.\n\nRete: " + ssid + "\nPassword: " + pwd); });
    }

    private void wifiUnplug(final String ssid, final String pwd, final String details) {
        String intro = "La camera ha accettato i dati Wi-Fi.\n\n" + details;
        new AlertDialog.Builder(this).setTitle("Ora stacca il cavo")
                .setMessage(intro + "\n\nStacca il cavo di rete, lasciando la camera accesa, poi premi Verifica.\nSe dopo la verifica la camera mostra ancora la vecchia rete, non ha salvato questi dati.")
                .setCancelable(false)
                .setPositiveButton("Verifica", (d, w) -> wifiVerify())
                .setNegativeButton("Resto sul cavo", (d, w) -> searchAgain()).show();
    }

    private void wifiVerify() {
        final AlertDialog d = new AlertDialog.Builder(this).setTitle("Cerco la camera sul Wi-Fi")
                .setMessage("Attendi…").setCancelable(false)
                .setNegativeButton("Interrompi", (x, w) -> wifiCheckRunning = false).show();
        wifiCheckRunning = true;
        network.execute(() -> {
            long start = System.currentTimeMillis();
            CameraClient.Found r = null;
            while (wifiCheckRunning && !destroyed && System.currentTimeMillis() - start < WIFI_CHECK_MS) {
                r = CameraClient.discover(prefs.getString("cam_uid", null), 3000);
                if (r != null && r.viaWifi) break;
                final boolean cable = r != null;
                final long left = (WIFI_CHECK_MS - (System.currentTimeMillis() - start)) / 1000;
                ui.post(() -> d.setMessage(cable ? "La camera risponde ancora dal cavo: staccalo per completare la prova."
                        : "Nessuna risposta per ora. Può servire qualche minuto (restano " + Math.max(0, left) + " s)."));
                r = null;
            }
            final CameraClient.Found found = r;
            final boolean cancelled = !wifiCheckRunning;
            wifiCheckRunning = false;
            if (found != null) { useCamera(found); showNetwork(found); }
            ui.post(() -> {
                if (destroyed) return;
                d.dismiss();
                if (found != null) {
                    message("Wi-Fi funzionante", "La camera ora è sul Wi-Fi con indirizzo " + found.ip + ". Il cavo non serve più.");
                    if (player != null) player.reconnect();
                } else if (!cancelled) {
                    message("Camera non trovata sul Wi-Fi", "Rimetti il cavo e aspetta un minuto: l'app si ricollega da sola. Poi controlla la password e riprova.");
                }
            });
        });
    }

    private void searchAgain() {
        toast("Cerco la camera…");
        network.execute(() -> {
            String before = camIp;
            CameraClient.Found r = findCamera();
            if (r == null) ui.post(() -> toast("Camera non trovata"));
            else {
                ui.post(() -> {
                    toast("Camera trovata: " + r.ip);
                    if (!r.ip.equals(before) && player != null) player.reconnect();
                });
                refreshState();
            }
        });
    }

    private void manualIp() {
        final String ip = etIp.getText().toString().trim();
        network.execute(() -> {
            CameraClient.Found r = CameraClient.byIp(ip, null, 3000);
            if (r != null) switchTo(r);
            else ui.post(() -> toast("A questo indirizzo non c'è una camera compatibile"));
        });
    }

    private void switchTo(CameraClient.Found r) {
        useCamera(r);
        showNetwork(r);
        refreshState();
        ui.post(() -> { toast("Camera: " + r.ip); if (player != null) player.reconnect(); });
    }

    private void chooseCamera() {
        toast("Cerco le camere in rete…");
        network.execute(() -> {
            final List<CameraClient.Found> all = CameraClient.discoverAll(3500);
            ui.post(() -> {
                if (destroyed) return;
                if (all.isEmpty()) { toast("Nessuna camera trovata"); return; }
                String[] items = new String[all.size()];
                for (int i = 0; i < items.length; i++) {
                    String u = all.get(i).uid;
                    items[i] = "…" + u.substring(Math.max(0, u.length() - 6)) + "   (" + all.get(i).ip + ")";
                }
                new AlertDialog.Builder(this).setTitle("Scegli la camera")
                        .setItems(items, (d, i) -> network.execute(() -> switchTo(all.get(i))))
                        .setNegativeButton("Annulla", null).show();
            });
        });
    }

    // ---------------- Aggiornamenti ----------------

    private void checkUpdate(final boolean manual) {
        updates.execute(() -> {
            try {
                final Updater.Release r = Updater.check(this);
                ui.post(() -> {
                    if (destroyed) return;
                    if (r != null) offerUpdate(r);
                    else if (manual) toast("Hai già l'ultima versione");
                });
            } catch (IOException e) {
                log("Aggiornamenti: " + e.getMessage());
                if (manual) ui.post(() -> toast("Controllo non riuscito: verifica la connessione a Internet"));
            }
        });
    }

    private void offerUpdate(final Updater.Release r) {
        new AlertDialog.Builder(this).setTitle("È disponibile CamCtl " + r.version)
                .setMessage(r.notes.isEmpty() ? "Vuoi aggiornare ora?" : r.notes)
                .setPositiveButton("Aggiorna", (d, w) -> startUpdate(r))
                .setNegativeButton("Più tardi", null).show();
    }

    private void startUpdate(final Updater.Release r) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingUpdate = r;
            new AlertDialog.Builder(this).setTitle("Serve un permesso")
                    .setMessage("Nella prossima schermata consenti a CamCtl di installare app, poi torna indietro. Serve una volta sola.")
                    .setPositiveButton("Continua", (d, w) -> startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName()))))
                    .setNegativeButton("Annulla", (d, w) -> pendingUpdate = null).show();
            return;
        }
        final AlertDialog d = new AlertDialog.Builder(this).setTitle("Aggiornamento")
                .setMessage("Scarico…").setCancelable(false).show();
        updates.execute(() -> {
            String error = null;
            try {
                java.io.File f = Updater.download(this, r, p -> ui.post(() -> d.setMessage("Scarico… " + p + "%")));
                Updater.install(this, f);
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
                log("Aggiornamento: " + e);
            }
            final String err = error;
            ui.post(() -> {
                if (destroyed) return;
                d.dismiss();
                if (err != null) message("Aggiornamento non riuscito", err);
            });
        });
    }

    // ---------------- Interfaccia ----------------

    private void buildUi() {
        LinearLayout root = column();
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(0xFF121212);

        videoBox = new FrameLayout(this);
        videoBox.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        videoBox.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(videoBox);

        status = text("Cerco la camera…", 14, AMBER);
        status.setPadding(dp(16), dp(10), dp(16), dp(6));
        root.addView(status);

        LinearLayout c = column();
        c.setPadding(dp(16), 0, dp(16), dp(24));
        controls = new ScrollView(this);
        controls.addView(c);
        root.addView(controls, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout media = row();
        btnRecord = button("● Registra", v -> toggleRecording());
        media.addView(btnRecord, weight());
        media.addView(button("Scatta foto", v -> takePhoto()), weight());
        c.addView(media);
        LinearLayout voice = row();
        btnListen = button("Audio: spento", v -> toggleListening());
        voice.addView(btnListen, weight());
        btnTalk = button("Tieni premuto per parlare", null);
        btnTalk.setOnTouchListener(this::onTalkTouch);
        voice.addView(btnTalk, weight());
        c.addView(voice);

        c.addView(title("Comandi"));
        // La camera non comunica lo stato di luce e sorveglianza: due pulsanti invece di un interruttore ingannevole.
        // 5029 State=1 risponde ok ma non accende: il faretto si accende con la visione notturna e si spegne con State=0.
        LinearLayout light = row();
        light.addView(text("Luce", 16, Color.WHITE), weight());
        light.addView(button("Accendi", v -> {
            send("Luce accesa", null, "Night", "1", "4089", CameraClient.f("Night", "1"));
            refreshState();
        }));
        light.addView(button("Spegni", v -> send("Luce spenta", null, null, null, "5029", CameraClient.f("State", "0"))));
        c.addView(light);
        c.addView(onOff("Sorveglianza", "5049", "Switch", CameraClient.f("Type", "0")));
        swMotion = toggle(c, "Rilevamento movimento", "4087", "Motion", "Motion");
        swNoise = toggle(c, "Rilevamento rumore", "4085", "Noise", "Noise");
        swSafety = toggle(c, "Sicurezza generale (AllSafety)", "4055", "AllSafety", "AllSafety");

        c.addView(title("Impostazioni della camera"));
        swHd = toggleView(c, "Risoluzione Full HD (spento: 640×480)");
        swHd.setChecked(prefs.getBoolean("hd", true));
        swHd.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("hd", on).apply();
            if (player != null) { stopPlayer(); startPlayer(); }
        });
        swNight = toggle(c, "Visione notturna", "4089", "Night", "Night");
        c.addView(text("È legata al faretto: attivandola si accende, e accendendo la luce si attiva. Per spegnere solo il faretto usa Luce → Spegni.", 13, GREY));
        swWdr = toggle(c, "Controluce (WDR)", "4063", "WDR", "WDR");
        LinearLayout img = row();
        img.addView(button("Specchia", v -> send("Specchia", null, null, null, "15")), weight());
        img.addView(button("Capovolgi", v -> send("Capovolgi", null, null, null, "16")), weight());
        img.addView(button("Colori…", v -> colorDialog()), weight());
        c.addView(img);
        sdInfo = text("Scheda SD: …", 15, Color.WHITE);
        c.addView(sdInfo);
        swLoop = toggle(c, "Registrazione ciclica su SD", "4057", "LoopVideo", "LoopVideo");
        LinearLayout dur = row();
        dur.addView(text("Durata registrazioni su SD", 16, Color.WHITE), weight());
        btnDuration = button("…", v -> durationDialog());
        dur.addView(btnDuration);
        c.addView(dur);

        c.addView(title("Rete della camera"));
        netInfo = text("Ricerca in corso…", 15, Color.WHITE);
        c.addView(netInfo);
        apInfo = text("", 14, GREY);
        apInfo.setVisibility(View.GONE);
        c.addView(apInfo);
        LinearLayout r = row();
        r.addView(button("Cerca di nuovo", v -> searchAgain()), weight());
        r.addView(button("Configura Wi-Fi", v -> wifiStart()), weight());
        c.addView(r);
        c.addView(text("Indirizzo manuale (se la ricerca non la trova)", 13, GREY));
        r = row();
        etIp = edit("es. 192.168.27.50", prefs.getString("cam_ip", ""));
        r.addView(etIp, weight());
        r.addView(button("Connetti", v -> manualIp()));
        c.addView(r);

        c.addView(title("App"));
        c.addView(text("Versione " + Updater.currentVersion(this), 15, Color.WHITE));
        c.addView(button("Controlla aggiornamenti", v -> checkUpdate(true)));

        final Button adv = button("Mostra avanzate", null);
        c.addView(adv);
        advanced = column();
        advanced.setVisibility(View.GONE);
        adv.setOnClickListener(v -> {
            boolean open = advanced.getVisibility() != View.VISIBLE;
            advanced.setVisibility(open ? View.VISIBLE : View.GONE);
            adv.setText(open ? "Nascondi avanzate" : "Mostra avanzate");
        });
        c.addView(advanced);

        swAudio = toggle(advanced, "Audio sul flusso RTSP", "4004", "RtspAudioSwitch", null);
        advanced.addView(button("Cambia camera", v -> chooseCamera()));
        advanced.addView(text("Comando manuale: codice e campi (es. 5029 e State=1; separa più campi con ;)", 13, GREY));
        r = row();
        etCode = edit("codice", "4016");
        r.addView(etCode, weight());
        etFields = edit("campi", "");
        r.addView(etFields, weight());
        r.addView(button("Invia", v -> manualCommand()));
        advanced.addView(r);
        advanced.addView(text("Registro", 13, GREY));
        tvLog = text("", 11, GREY);
        tvLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        tvLog.setTextIsSelectable(true);
        advanced.addView(tvLog);

        setContentView(root);
    }

    private void durationDialog() {
        final String[] values = {"30", "45", "60", "120"};
        new AlertDialog.Builder(this).setTitle("Durata registrazioni su SD")
                .setItems(new String[]{"30 secondi", "45 secondi", "60 secondi", "120 secondi"}, (d, i) -> {
                    final CharSequence old = btnDuration.getText();
                    btnDuration.setText(values[i] + " s");
                    send("Durata", () -> btnDuration.setText(old), "RecordDuration", values[i], "4059", CameraClient.f("Duration", values[i]));
                }).setNegativeButton("Annulla", null).show();
    }

    /** La camera applica i colori ma alla lettura (5000) risponde sempre 50: i valori impostati si ricordano nell'app. */
    private void colorDialog() {
        final String[] fields = {"Brightness", "Contrast", "Saturation", "Hue"}, names = {"Luminosità", "Contrasto", "Saturazione", "Tonalità"};
        final SeekBar[] bars = new SeekBar[4];
        LinearLayout box = column();
        box.setPadding(dp(24), dp(8), dp(24), 0);
        for (int i = 0; i < 4; i++) {
            box.addView(text(names[i], 14, GREY));
            bars[i] = new SeekBar(this);
            bars[i].setMax(100);
            bars[i].setProgress(prefs.getInt("col_" + fields[i], 50));
            box.addView(bars[i]);
        }
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Colori dell'immagine").setView(box)
                .setPositiveButton("Applica", null).setNeutralButton("Predefiniti", null).setNegativeButton("Chiudi", null).show();
        View.OnClickListener apply = v -> {
            String[][] f = new String[4][];
            SharedPreferences.Editor e = prefs.edit();
            for (int i = 0; i < 4; i++) {
                f[i] = CameraClient.f(fields[i], String.valueOf(bars[i].getProgress()));
                e.putInt("col_" + fields[i], bars[i].getProgress());
            }
            e.apply();
            send("Colori", null, null, null, "5002", f);
        };
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(apply);
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            for (SeekBar b : bars) b.setProgress(50);
            apply.onClick(v);
        });
    }

    private void manualCommand() {
        final String code = etCode.getText().toString().trim();
        final List<String[]> fields = new ArrayList<>();
        for (String p : etFields.getText().toString().split(";")) {
            int eq = p.indexOf('=');
            if (eq > 0) fields.add(CameraClient.f(p.substring(0, eq).trim(), p.substring(eq + 1)));
        }
        run(() -> {
            CameraClient.Frame r = CameraClient.command(camIp, 8000, code, fields.toArray(new String[0][]));
            log(code + " → " + (r == null ? "nessuna risposta" : r.toString()));
        }, null);
    }

    private View onOff(String label, String code, String field, String[]... extra) {
        LinearLayout r = row();
        r.addView(text(label, 16, Color.WHITE), weight());
        for (final String v : new String[]{"1", "0"}) {
            final String[][] fields = new String[extra.length + 1][];
            fields[0] = CameraClient.f(field, v);
            System.arraycopy(extra, 0, fields, 1, extra.length);
            boolean on = v.equals("1");
            r.addView(button(on ? "Accendi" : "Spegni", x -> send(label + (on ? " accesa" : " spenta"), null, null, null, code, fields)));
        }
        return r;
    }

    private Switch toggleView(LinearLayout parent, String label) {
        Switch s = new Switch(this);
        s.setText(label);
        s.setTextSize(16);
        s.setPadding(0, dp(12), 0, dp(12));
        parent.addView(s);
        return s;
    }

    private Switch toggle(LinearLayout parent, final String label, final String code, final String field, final String key) {
        final Switch s = toggleView(parent, label);
        s.setTag(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton v, boolean on) {
                send(label, () -> setSwitch(s, !on), key, on ? "1" : "0", code, CameraClient.f(field, on ? "1" : "0"));
            }
        });
        s.setOnCheckedChangeListener((android.widget.CompoundButton.OnCheckedChangeListener) s.getTag());
        return s;
    }

    /** Aggiorna l'interruttore senza inviare il comando alla camera. */
    private void setSwitch(Switch s, boolean on) {
        s.setOnCheckedChangeListener(null);
        s.setChecked(on);
        s.setOnCheckedChangeListener((android.widget.CompoundButton.OnCheckedChangeListener) s.getTag());
    }

    private void message(String t, String m) {
        if (!destroyed) new AlertDialog.Builder(this).setTitle(t).setMessage(m).setPositiveButton("OK", null).show();
    }

    private void toast(String s) { if (!destroyed) Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private void setStatus(final int color, final String s) {
        ui.post(() -> { status.setTextColor(color); status.setText("● " + s); });
    }

    private void log(final String s) {
        android.util.Log.i("CamCtl", s);
        ui.post(() -> {
            logBuf.append(s).append('\n');
            if (logBuf.length() > 12000) logBuf.delete(0, 4000);
            tvLog.setText(logBuf);
        });
    }

    private LinearLayout column() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); return l; }
    private LinearLayout row() { LinearLayout l = new LinearLayout(this); l.setGravity(Gravity.CENTER_VERTICAL); return l; }
    private LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, -2, 1); }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, dp(6), 0, dp(6));
        return t;
    }

    private TextView title(String s) {
        TextView t = text(s, 18, 0xFF90CAF9);
        t.setPadding(0, dp(18), 0, dp(4));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private EditText edit(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        return e;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
