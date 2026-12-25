package nav.dash;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.*;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.*;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import nav.dash.link.DashLink;
import nav.dash.link.DashProtocol;
import nav.dash.link.VideoRtp;

import java.io.*;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import rikka.shizuku.Shizuku;

public class DashService extends Service {
    static final String TAG = "DashNav";

    // Base virtual display dimensions
    static final int BASE_VW = 1600, BASE_VH = 760, BASE_VDPI = 140;
    static final float ARROW_X = 0.7225f, ARROW_Y = 0.93f;
    static final int BASE_CW = 520, BASE_CH = 297;

    private int vw = BASE_VW, vh = BASE_VH, vdpi = BASE_VDPI;
    private Rect cropRect = computeCrop(BASE_VW, BASE_VH, BASE_CW, BASE_CH);
    static volatile int latencyMode = 1;

    static Rect computeCrop(int w, int h, int cw, int ch) {
        int left = Math.round(w * ARROW_X - cw / 2f), top = Math.round(h * ARROW_Y - ch * 0.85f);
        left = Math.max(0, Math.min(w - cw, left));
        top = Math.max(0, Math.min(h - ch, top));
        return new Rect(left, top, left + cw, top + ch);
    }

    static final int OW = Overlay.W, OH = Overlay.H;
    static final int FPS_MIN = 4, FPS_START = 6, FPS_MAX = 12, FPS_NOACK = 10;   // NOACK: dash that never acknowledges frames
    static final String MAPS = NavState.MAPS;

    static volatile String status = "Ready", linkStatus = "", detail = "", lastJoystick = "";
    static volatile boolean active;
    static volatile ObdLink obdNow;
    static volatile float speedKmh;
    static volatile String probeStatus = "";
    static volatile DashLink linkNow;

    static volatile String notifTitle = "", notifText = "", notifSub = "";
    static volatile boolean notifMusic;
    static volatile long notifTime = 0;
    static volatile boolean msgPopups = true;
    // Power button: true = the phone sleeps normally (the original 1.0.1 way: Maps' picture freezes for 1-2 min after each sleep), false = wake it again and switch only the panel off (default)
    private volatile boolean sleepMode = false;

    // Messages come from the Shizuku helper's `dumpsys notification` (same path as Maps and calls):
    // no notification-access permission. Anything already in the tray at start is not announced.
    private volatile java.util.HashSet<String> seenMsgs = null;
    private String lastDiag = "";
    private synchronized void messages(Bundle b) {
        java.util.ArrayList<String> dg = b.getStringArrayList("msgdiag");
        String dgs = dg == null ? "" : dg.toString();
        if (!dgs.equals(lastDiag)) { lastDiag = dgs; if (dg != null && !dg.isEmpty()) RideLog.add("tray: " + dgs); }   // package names and lengths only
        java.util.ArrayList<String> now = b.getStringArrayList("msgs");
        if (now == null) now = new java.util.ArrayList<>();
        java.util.HashSet<String> cur = new java.util.HashSet<>(now);
        java.util.HashSet<String> prev = seenMsgs;
        seenMsgs = cur;                      // also drops dismissed messages, so a repeat later shows again
        if (prev == null) return;            // first feed: baseline only
        String fresh = null;
        for (String m : now) if (!prev.contains(m)) fresh = m;   // newest unseen wins
        if (fresh == null) return;
        String[] p = fresh.split("\u0001", 3);
        if (p.length == 3) onMessage(p[1], p[2]);
    }

    private volatile boolean listenerOn;      // notification access granted: the listener supplies messages (full text)
    private void onMessage(String title, String text) { if (!listenerOn) popup(title, text, "tray"); }

    private static String lastPopupSig = ""; private static long lastPopupAt;
    /** A chat message for the dash card, from the tray dump or the notification listener. Same message within 15 s is shown once. */
    static synchronized void popup(String title, String text, String source) {
        if (!active || !msgPopups) return;
        String ti = clip(title, 40), t = clip(text, 120);
        if (ti.isEmpty() && t.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        String sig = ti + "|" + t;
        if (sig.equals(lastPopupSig) && now - lastPopupAt < 15_000) return;
        lastPopupSig = sig; lastPopupAt = now;
        notifTitle = ti; notifText = t; notifSub = ""; notifMusic = false; notifTime = now;
        RideLog.add("message popup (" + source + ")");        // no sender or text in the log
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > max ? s.substring(0, max - 1) + "\u2026" : s;
    }

    private volatile boolean running, panelOff, riderDark, mapsOnDash, movingMaps;
    private volatile int callPhase, fps = FPS_START, displayId = -1;
    private volatile long callStart, navLostAt, lastPowerAt, arrivedAt;
    private final long[] perf = new long[4];
    private volatile String caller = "";
    private volatile Bitmap callerPhoto; private String photoKey = "";
    private volatile long strayUntil, lastStrayCheck;
    private volatile long lastLeftM = -1;                    // remaining distance when navigation was last active
    private volatile long lastContinueTry; private volatile int continueTries;
    private volatile long dashUiUntil;                       // the dash is showing its own screens (contact lists...): joystick is theirs
    static volatile String listenerCaller = ""; static volatile long listenerCallerAt;
    /** Caller name from the call notification (needs notification access). */
    static void noteCaller(String who) { if (who != null && !who.isEmpty()) { listenerCaller = who; listenerCallerAt = SystemClock.elapsedRealtime(); } }
    private volatile DashProtocol.Media music;
    private volatile byte[] artJpeg;            // cover of the current track, 75x75 JPEG
    private volatile String lastSong = null;     // null until the first feed: no popup for the song already playing
    private Thread feeder;
    private String wifiPrefix;
    private volatile long fakeRingUntil, fakeCallUntil;
    private BroadcastReceiver screenOff;
    private DisplayManager.DisplayListener phoneDisplay;
    private IDashHelper helper;
    private DashLink link;
    private DashLists lists;           // the dash's phone and message screens
    private Encoder enc;
    private Paint frameFilter;
    private PowerManager.WakeLock wake, cpuWake;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private String dest; private int seconds;
    private Settings settings;

    private final Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
            new ComponentName(BuildConfig.APPLICATION_ID, DashHelper.class.getName()))
            .daemon(false).processNameSuffix("helper").debuggable(BuildConfig.DEBUG).version(BuildConfig.VERSION_CODE);

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            helper = IDashHelper.Stub.asInterface(b);
            try { helper.setClient(new Binder()); } catch (RemoteException e) { Log.e(TAG, "setClient", e); }
            new Thread(DashService.this::run, "dash-engine").start();
        }
        @Override public void onServiceDisconnected(ComponentName n) { helper = null; if (running) { running = false; set("Helper stopped"); } }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onDestroy() {
        try { Encoder e = enc; if (e != null && e.current() != null) e.current().finish(); } catch (Exception ignored) {}
        RideLog.stop();
        if (wake != null && wake.isHeld()) wake.release();
        if (cpuWake != null && cpuWake.isHeld()) cpuWake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int fgs = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            fgs |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        startForeground(1, note("Starting…"), fgs);

        SharedPreferences prefs = getSharedPreferences("dash_perf", MODE_PRIVATE);
        latencyMode = prefs.getInt("latency_mode", 1);
        msgPopups = prefs.getBoolean("msg_popups", true);
        sleepMode = prefs.getBoolean("screen_sleep_v2", false);

        if (intent != null && intent.hasExtra("latency_mode")) {
            int reqMode = Math.max(0, Math.min(2, intent.getIntExtra("latency_mode", 1)));
            applyLatencyMode(reqMode, false);
            if (running) return START_NOT_STICKY;
        }

        if (intent != null && intent.getBooleanExtra("stop", false)) { stopAll(); return START_NOT_STICKY; }
        if (intent != null && intent.getBooleanExtra("probe", false)) {
            DashLink l = linkNow;
            if (running && l != null && l.streaming()) { RideLog.add("bike data test started"); BikeProbe.start(this, l, obd); }
            else probeStatus = "Connect to the bike first (Start on dash, ignition on)";
            return START_NOT_STICKY;
        }
        if (BuildConfig.DEBUG && intent != null && intent.hasExtra("fake_call")) { fakeCall(intent.getStringExtra("fake_call")); return START_NOT_STICKY; }
        if (BuildConfig.DEBUG && intent != null && intent.hasExtra("fake_msg")) { fakeMsg(intent.getStringExtra("fake_msg")); return START_NOT_STICKY; }
        if (BuildConfig.DEBUG && intent != null && intent.hasExtra("fake_nav")) { fakeNav(intent.getStringExtra("fake_nav"), intent.getIntExtra("fake_m", 400)); return START_NOT_STICKY; }
        if (running) return START_NOT_STICKY;

        settings = new Settings(this);
        dest = intent == null ? null : intent.getStringExtra("dest");
        if (dest != null && dest.trim().isEmpty()) dest = null;
        seconds = intent == null ? 0 : intent.getIntExtra("seconds", 0);

        if (!Shizuku.pingBinder()) { fail("Shizuku isn't running: open Shizuku and tap Start"); return START_NOT_STICKY; }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) { fail("Allow Dash Nav in Shizuku first"); return START_NOT_STICKY; }

        float scale = (latencyMode == 2) ? 0.75f : 1.0f;
        vw = Math.round(BASE_VW * scale);
        vh = Math.round(BASE_VH * scale);
        vdpi = Math.round(BASE_VDPI * scale);
        cropRect = computeCrop(vw, vh, Math.round(BASE_CW * scale), Math.round(BASE_CH * scale));

        running = true; active = true; panelOff = false; riderDark = false; mapsOnDash = false; fps = FPS_START;
        linkStatus = ""; detail = ""; set("Starting…");

        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "dashnav:ride");
        wake.acquire(12 * 60 * 60 * 1000L);
        // the screen lock above doesn't survive the power button: keep CPU + Wi-Fi up so the dash link keeps streaming
        cpuWake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dashnav:cpu");
        cpuWake.setReferenceCounted(false); cpuWake.acquire(12 * 60 * 60 * 1000L);
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                @SuppressWarnings("deprecation") int mode = android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "dashnav:wifi"); wifiLock.setReferenceCounted(false); wifiLock.acquire();
            }
        } catch (Exception e) { Log.w(TAG, "wifi lock", e); }

        RideLog.start(this);
        // if the app dies, say why in the ride log (the last log just stopped after one second)
        final Thread.UncaughtExceptionHandler prevHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            RideLog.add("CRASH in " + t.getName() + ": " + e);
            StackTraceElement[] st = e.getStackTrace();
            for (int i = 0; i < Math.min(8, st.length); i++) RideLog.add("    at " + st[i]);
            if (prevHandler != null) prevHandler.uncaughtException(t, e);
        });
        RideLog.add("screen off mode: " + (sleepMode ? "phone sleeps normally" : "panel off, phone kept awake (default)"));
        RideLog.add("start · latency mode " + latencyLabel(latencyMode) + " (" + vw + "x" + vh + ") · destination " + (dest == null ? "none" : "typed"));
        Shizuku.bindUserService(args, conn);
        watchPowerButton();
        startGps();

        seenMsgs = null; lastSong = null;
        String en = android.provider.Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        listenerOn = en != null && en.contains(getPackageName());
        RideLog.add("chat messages: " + (listenerOn ? "via notification access" : "via tray dump (WhatsApp text not readable this way)"));

        return START_NOT_STICKY;
    }

    private void applyLatencyMode(int mode, boolean showBadge) {
        latencyMode = Math.max(0, Math.min(2, mode));
        getSharedPreferences("dash_perf", MODE_PRIVATE).edit().putInt("latency_mode", latencyMode).apply();
        if (frameFilter != null) frameFilter.setFilterBitmap(latencyMode == 0);
        Encoder e = enc;
        if (e != null) { e.bitrate(fps); e.keyframe(); }
        RideLog.add("perf: switched to " + latencyLabel(latencyMode));
        if (showBadge) badge("Map: " + latencyLabel(latencyMode));
    }

    static String latencyLabel(int mode) { return mode == 0 ? "High quality" : mode == 2 ? "Low latency" : "Balanced"; }

    private void run() {
        ImageReader reader = ImageReader.newInstance(vw, vh, PixelFormat.RGBA_8888, 3,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
        long lastSnap = 0, lastAdapt = 0, start = SystemClock.elapsedRealtime(), sentAtAdapt = 0, ackedAtAdapt = 0;
        long videoAt = SystemClock.elapsedRealtime();
        long lastNewImg = SystemClock.elapsedRealtime(), lastKick = 0; int noAck = 0;
        long lastStat = 0, sentAtStat = 0, bytesAtStat = 0, keysAtStat = 0, ackFAtStat = 0, ackKAtStat = 0, lastBlackCheck = 0;
        RideVideo video = null;
        Image held = null;
        try {
            displayId = helper.createDisplay(reader.getSurface(), vw, vh, vdpi);
            if (displayId < 0) { set("Couldn't create the hidden display"); return; }
            feedOnce();
            startMaps();
            feeder = new Thread(this::feedLoop, "dash-feed"); feeder.start();

            final VideoRtp v = new VideoRtp(p -> { DashLink l = link; if (l != null) l.sendRtp(p); });
            if (settings.record()) video = new RideVideo(this);
            enc = new Encoder(v, video);
            lists = new DashLists(this);
            DashLink.Config lc = settings.linkConfig();
            link = new DashLink(this, lc, this::navFields, new DashLink.Listener() {
                @Override public void onState(DashLink.State s, String d) {
                    linkStatus = d; RideLog.add("dash link: " + s + " · " + d);
                    if (running) set(s == DashLink.State.STREAMING ? (mapsOnDash ? "On the dash" : "On the dash (waiting for navigation)") : "Waiting for the dash");
                    if (s == DashLink.State.STREAMING) { v.waitForKeyframe(); if (enc != null) enc.keyframe(); DashLists dl = lists; if (dl != null) dl.sendSms(link); }
                    updatePhoneScreen();
                }
                @Override public void onButton(int code) { button(code); }
                @Override public void onDashList(int a, int list) { dashUiUntil = SystemClock.elapsedRealtime() + 20_000; DashLists dl = lists; if (dl != null) dl.onDashEvent(link, a, list); }
                @Override public void onDashLearned(String ssid, String bssid) { settings.dash(ssid, bssid); }
                @Override public void onUserCancelled() { set("Cancelled"); running = false; }
            });
            link.start(); linkNow = link;
            if (settings.rpmBar() && !settings.obdAddress().isEmpty()
                    && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                obd = new ObdLink(this, settings.obdAddress(), settings.obdClassic()); obd.start(); obdNow = obd;
                RideLog.add("rpm bar: OBD adapter " + (settings.obdClassic() ? "(classic Bluetooth)" : "(Bluetooth LE)"));
            }

            Overlay overlay = new Overlay();
            frameFilter = new Paint();
            frameFilter.setFilterBitmap(latencyMode == 0);
            Rect dst = new Rect(0, 0, OW, OH); // Full canvas size for map
            Bitmap frame = null;
            while (running) {
                long t0 = SystemClock.elapsedRealtime();
                if (seconds > 0 && t0 - start > seconds * 1000L) break;
                long tA = SystemClock.elapsedRealtimeNanos();
                Image img = reader.acquireLatestImage();
                if (img != null) {
                    HardwareBuffer hb = img.getHardwareBuffer();
                    Bitmap b = hb == null ? null : Bitmap.wrapHardwareBuffer(hb, null);
                    if (hb != null) hb.close();
                    if (b != null) { if (held != null) held.close(); held = img; frame = b; lastNewImg = t0; } else img.close();
                }
                NavState.Nav nav = NavState.current;
                if (menuOpen && t0 - menuAt > 20_000) closeMenu();
                long tB = SystemClock.elapsedRealtimeNanos();
                Canvas c = enc.surface.lockHardwareCanvas();
                long tC = SystemClock.elapsedRealtimeNanos();
                try { paintFrame(c, frame, nav, overlay, frameFilter, dst); }
                finally { enc.surface.unlockCanvasAndPost(c); }
                long tD = SystemClock.elapsedRealtimeNanos();
                perf[0] += tB - tA; perf[1] += tC - tB; perf[2] += tD - tC; perf[3]++;
                if (perf[3] == 24) { Log.i(TAG, String.format(Locale.US, "perf ms/frame: acquire %.1f lock %.1f draw+post %.1f · target %d fps", perf[0] / 24e6, perf[1] / 24e6, perf[2] / 24e6, fps)); perf[0] = perf[1] = perf[2] = perf[3] = 0; }
                boolean lostNow = lastFix > 0 && t0 - lastFix > 8_000;            // the phone has had no GPS fix for 8 s
                if (lostNow != gpsLost) {
                    gpsLost = lostNow; kickStage = 0;
                    if (lostNow) { gpsLostAt = t0; lastBuzz = t0; buzz(); }
                    RideLog.add(lostNow ? "gps: no fix for 8 s (phone screen " + screenLabel() + ", " + gpsInfo() + ")" : "gps: fix back (" + gpsInfo() + ")");
                }
                if (gpsLost) {
                    long dur = t0 - gpsLostAt;
                    if (kickStage == 0 && dur > 45_000) { kickStage = 1; kickGps(1); }          // 45 s without GPS: refresh and restart our request
                    else if (kickStage == 1 && dur > 120_000) { kickStage = 2; kickGps(2); }    // 2 min: switch location off and on
                    if (t0 - lastBuzz > 60_000) { lastBuzz = t0; buzz(); }                      // keep telling the rider, phone in the pocket
                }
                if (t0 - lastStat > 30_000) { lastStat = t0; RideLog.add(String.format(Locale.US, "stats: %d fps \u00b7 feed %d ms \u00b7 battery %.0f C \u00b7 %s \u00b7 %s \u00b7 phone screen %s", fps, feedMs, batteryTemp(), detail, gpsInfo(), screenLabel())); }
                if (MainActivity.visible && t0 - lastSnap > 3_000) { snapshot(frame, overlay, nav); lastSnap = t0; }
                if (video != null && t0 - videoAt > (BuildConfig.DEBUG ? 60_000 : 5 * 60_000)) { enc.rotate(new RideVideo(this)); videoAt = t0; }
                if (mapsOnDash && t0 - lastBlackCheck >= 2_000) { lastBlackCheck = t0; checkMapsDrawing(frame, t0); }
                if (mapsOnDash && nav.active() && !gpsLost && t0 - lastNewImg > 12_000 && t0 - lastKick > 12_000) {   // no GPS = Maps legitimately stands still: do not relaunch it   // frozen picture
                    lastKick = t0; RideLog.add("maps: no new frames for 12 s, bringing it back");
                    IDashHelper hk = helper; if (hk != null) resumeMaps(hk);
                    Encoder ek = enc; if (ek != null) ek.keyframe();
                }
                DashLink l = link;
                if (l != null && l.streaming() && t0 - lastAdapt > 3_000) {
                    long sent = v.frames, acked = l.acksKey + l.acksFrame;
                    long ds = sent - sentAtAdapt, da = acked - ackedAtAdapt;
                    if (lastAdapt > 0 && ds > 0 && acked > 0) {
                        double ratio = (double) da / ds; int before = fps;
                        noAck = da == 0 ? noAck + 1 : 0;
                        // your logs: 0 of 12 frames acknowledged in every window while the map is shown fine,
                        // which pinned the rate to the 4 fps minimum and the bitrate to its floor (blocky, laggy map)
                        if (noAck >= 2) fps = FPS_NOACK;
                        else if (ratio >= 0.92 && fps < FPS_MAX) fps++;
                        else if (ratio < 0.75 && fps > FPS_MIN) fps = Math.max(FPS_MIN, fps - 2);
                        if (fps != before) enc.bitrate(fps);
                        detail = String.format(Locale.US, "%d fps (%s) · %d/%d acked", fps, latencyLabel(latencyMode), da, ds);
                    }
                    sentAtAdapt = sent; ackedAtAdapt = acked; lastAdapt = t0;
                }
                SystemClock.sleep(Math.max(0, 1000 / fps - (SystemClock.elapsedRealtime() - t0)));
            }
            set("Stopped");
        } catch (Throwable t) {
            Log.e(TAG, "engine", t); set("Error: " + t.getMessage());
        } finally {
            try { if (feeder != null) feeder.interrupt(); } catch (Exception ignored) {}
            try { if (link != null) link.stop(); } catch (Exception ignored) {}
            try { if (enc != null) enc.release(); } catch (Exception ignored) {}
            try { if (video != null && enc != null && enc.current() != null) enc.current().finish(); else if (video != null) video.finish(); } catch (Exception ignored) {}
            RideLog.add("stop · " + status); RideLog.stop();
            try { if (helper != null) helper.release(); } catch (Exception ignored) {}
            if (held != null) held.close();
            reader.close();
            running = false;
            new Handler(Looper.getMainLooper()).post(this::stopAll);
        }
    }

    private void startMaps() throws RemoteException {
        if (dest == null) {
            if (NavState.current.active()) takeOver();
            else set("Waiting for navigation: start it in Google Maps");
            return;
        }
        String[] task = helper.mapsTask().trim().split(" ");
        if (NavState.current.active() || task.length == 2) {
            helper.stopMaps();
            for (int i = 0; i < 30 && NavState.current.active(); i++) SystemClock.sleep(100);
            NavState.reset();
        }
        set("Opening Google Maps…");
        helper.startOnDisplay(displayId, "-n " + MAPS + "/com.google.android.maps.MapsActivity");
        mapsOnDash = true;
        for (int i = 0; i < 40 && helper.mapsTask().trim().split(" ").length != 2; i++) SystemClock.sleep(250);
        SystemClock.sleep(4000);
        String uri = "'google.navigation:q=" + Uri.encode(dest.replace("'", "")) + "&mode=l'";
        for (int attempt = 0; attempt < 2 && running; attempt++) {
            set("Navigating to " + dest);
            helper.startOnDisplay(displayId, "-a android.intent.action.VIEW -d " + uri + " " + MAPS);
            for (int i = 0; i < 80 && !NavState.current.active() && running; i++) { SystemClock.sleep(250); if (i % 4 == 3) feedOnce(); }
            if (NavState.current.active()) return;
        }
    }

    private volatile long blackSince; private volatile int blackFixes;
    private volatile ObdLink obd; private volatile boolean mapDark = true, fakeRpm;

    private int currentRpm() { return obd == null ? -1 : obd.liveRpm(); }

    private void checkMapsDrawing(Bitmap frame, long now) {
        boolean black = true;
        if (frame != null) {
            try {
                Bitmap soft = frame.copy(Bitmap.Config.ARGB_8888, false);
                int w = soft.getWidth(), h = soft.getHeight(), dark = 0, n = 0; long lum = 0;
                for (int y = 1; y < 8; y++) for (int x = 1; x < 12; x++) {
                    int c = soft.getPixel(x * w / 12, y * h / 8); n++;
                    int l = ((c >> 16 & 0xFF) * 3 + (c >> 8 & 0xFF) * 6 + (c & 0xFF)) / 10; lum += l;
                    if (l < 10) dark++;
                }
                soft.recycle(); black = dark >= n * 0.97;
                mapDark = lum / n < 110;
            } catch (Exception e) { return; }
        }
        if (!black) { if (blackSince > 0) RideLog.add("maps: drawing again"); blackSince = 0; return; }
        if (blackSince == 0) { blackSince = now; return; }
        if (now - blackSince >= 5_000 && blackFixes < 3) {
            blackFixes++; blackSince = now;
            IDashHelper hp = helper; if (hp != null) resumeMaps(hp);
        }
    }

    private void resumeMaps(IDashHelper hp) {
        try { hp.startOnDisplay(displayId, "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n " + MAPS + "/com.google.android.maps.MapsActivity"); }
        catch (Exception e) { Log.w(TAG, "resume maps", e); }
    }

    private float batteryTemp() {
        android.content.Intent b = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        return b == null ? 0 : b.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
    }

    private void takeOver() {
        IDashHelper hp = helper; if (hp == null || mapsOnDash || movingMaps) return;
        movingMaps = true;
        try {
            String[] task = hp.mapsTask().trim().split(" ");
            if (task.length != 2) return;
            if (Integer.parseInt(task[1]) == 0) {
                hp.startOnDisplay(0, "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n " + MAPS + "/com.google.android.maps.MapsActivity");
                SystemClock.sleep(1200);
                task = hp.mapsTask().trim().split(" ");
                if (task.length != 2) return;
            }
            hp.moveTask(Integer.parseInt(task[0]), displayId);
            mapsOnDash = true; navLostAt = 0; blackSince = 0; blackFixes = 0;
            SystemClock.sleep(400); resumeMaps(hp);
            set("On the dash");
            Encoder e = enc; if (e != null) e.keyframe();
            updatePhoneScreen();
        } catch (Exception e) { Log.w(TAG, "takeOver", e); }
        finally { movingMaps = false; }
    }

    /** Tap Maps' "Continue" button on the hidden display (next stop of a multi-stop route). */
    private void pressContinue() {
        IDashHelper hp = helper; if (hp == null || displayId < 0) return;
        try {
            String r = hp.tapText(displayId, "Continue|Resume navigation|Resume");
            if (!r.equals("none") || continueTries <= 1) RideLog.add("continue to next stop: " + r);
        } catch (Exception e) { RideLog.add("continue to next stop failed: " + e); }
    }

    private void giveBack() {
        IDashHelper hp = helper; if (hp == null || !mapsOnDash || movingMaps) return;
        movingMaps = true;
        RideLog.add("maps given back to the phone");
        try {
            String[] task = hp.mapsTask().trim().split(" ");
            if (task.length == 2 && Integer.parseInt(task[1]) == displayId) hp.moveTask(Integer.parseInt(task[0]), 0);
            mapsOnDash = false; dest = null;
            set("Waiting for navigation: start it in Google Maps");
            updatePhoneScreen();
        } catch (Exception e) { Log.w(TAG, "giveBack", e); }
        finally { movingMaps = false; }
    }

    private volatile String lastEtaState = "";

    private DashProtocol.NavFields navFields() {
        NavState.Nav n = NavState.current;
        DashProtocol.NavFields f = new DashProtocol.NavFields();
        if (!n.active() || !mapsOnDash) { f.title = "Dash Nav 2"; f.etaHHMM = new SimpleDateFormat("HHmm", Locale.US).format(new Date()); return f; }
        String etaState = n.arrive + "|" + (n.leftM >= 0);
        if (!etaState.equals(lastEtaState)) {
            lastEtaState = etaState;
            RideLog.add("band: arrival '" + n.arrive + "', remaining " + (n.leftM >= 0 ? String.format(Locale.US, "%.1f km", n.leftM / 1000.0) : "unknown"));
        }
        f.title = !n.street.isEmpty() ? n.street : NavText.clean(n.instruction);
        if (n.leftM >= 0) { f.totalDist = (int) Math.min(0xFFFF, Math.round(n.leftM / 100.0)); f.totalUnit = DashProtocol.UNIT_KM_TENTHS; }
        f.etaHHMM = NavText.hhmm(n.arrive);
        if (f.etaHHMM == null) f.etaHHMM = new SimpleDateFormat("HHmm", Locale.US).format(new Date());
        f.glyph = NavState.dashGlyph(n.kind);
        f.turnDist = round10(liveTurnMeters(n)); f.turnUnit = DashProtocol.UNIT_METERS;
        return f;
    }

    private Bitmap wallpaper; private long wallpaperStamp = -1;

    // ================= Royal Enfield overlay (all allocated once) =================
    private final Paint pDisc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pArrowDim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pArrowFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPopBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGold = new Paint();
    private final Paint pPop = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowR = new Path(), arrowL = new Path(), arrowS = new Path(), arrowU = new Path(), arrowO = new Path();
    private boolean paintsReady;
    private int cachedMeters = Integer.MIN_VALUE;
    private String cachedDist = "";

    static final float TURN_FULL_M = 400f;          // arrow starts filling here
    static final float C_R = 0.195f, C_X = 0.19f, C_GAP = 0.10f;   // turn circle: bottom-left, fractions of canvas
    static final long POPUP_MS = 8000;              // call-connected / message popup lifetime
    static final long FEED_MS = 1000, FEED_CALL_MS = 400;   // helper poll period: 1 s like the original app, faster only around calls
    private volatile long feedMs;                   // last helper feed() duration, for the stats log

    private void initPaints() {
        if (paintsReady) return;
        pDisc.setColor(0x8C10161B); pDisc.setStyle(Paint.Style.FILL);
        pRing.setColor(0xCC2A2118); pRing.setStyle(Paint.Style.STROKE); pRing.setStrokeWidth(2.5f);
        pArrowDim.setColor(0x99F29A2E); pArrowDim.setStyle(Paint.Style.FILL);
        pArrowFill.setColor(0xFFFFA32B); pArrowFill.setStyle(Paint.Style.FILL);
        pText.setColor(0xFFFFFFFF);
        pText.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        pText.setTextAlign(Paint.Align.CENTER);
        pPopBg.setColor(0xF5FFFFFF); pPopBg.setStyle(Paint.Style.FILL);
        pGold.setColor(0xFFD6A62B);
        pPop.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

        float r = OH * C_R, cx = OW * C_X, cy = OH - r - OH * C_GAP;
        float s = r * 1.2f;
        buildArrow(arrowR, cx - s / 2f, cy - s * 0.75f, s, false);
        buildArrow(arrowL, cx - s / 2f, cy - s * 0.75f, s, true);
        buildStraight(arrowS, cx - s / 2f, cy - s * 0.75f, s);
        buildUturn(arrowU, cx - s / 2f, cy - s * 0.75f, s);
        buildRound(arrowO, cx - s / 2f, cy - s * 0.75f, s);
        paintsReady = true;
    }

    private static void buildArrow(Path out, float x, float y, float s, boolean mirror) {
        float[][] p = {{0.25f,1f},{0.25f,0.30f},{0.60f,0.30f},{0.60f,0.10f},{1f,0.40f},
                       {0.60f,0.70f},{0.60f,0.50f},{0.45f,0.50f},{0.45f,1f}};
        out.reset();
        for (int i = 0; i < p.length; i++) {
            float px = mirror ? 1f - p[i][0] : p[i][0];
            float ax = x + px * s, ay = y + p[i][1] * s;
            if (i == 0) out.moveTo(ax, ay); else out.lineTo(ax, ay);
        }
        out.close();
    }

    private static void buildStraight(Path out, float x, float y, float s) {
        float[][] p = {{0.40f,1f},{0.40f,0.40f},{0.20f,0.40f},{0.50f,0.05f},{0.80f,0.40f},{0.60f,0.40f},{0.60f,1f}};
        out.reset();
        for (int i = 0; i < p.length; i++) {
            float ax = x + p[i][0] * s, ay = y + p[i][1] * s;
            if (i == 0) out.moveTo(ax, ay); else out.lineTo(ax, ay);
        }
        out.close();
    }

    /** U-turn (clockwise, left-hand traffic). */
    private static void buildUturn(Path out, float x, float y, float s) {
        float[][] p = {{0.15f,1f},{0.15f,0.12f},{0.77f,0.12f},{0.77f,0.62f},{0.89f,0.62f},{0.695f,0.95f},
                       {0.50f,0.62f},{0.62f,0.62f},{0.62f,0.27f},{0.30f,0.27f},{0.30f,1f}};
        out.reset();
        for (int i = 0; i < p.length; i++) {
            float ax = x + p[i][0] * s, ay = y + p[i][1] * s;
            if (i == 0) out.moveTo(ax, ay); else out.lineTo(ax, ay);
        }
        out.close();
    }

    /** Roundabout: ring (hole holds the exit number) + entry stub below + exit arrow above. */
    private static void buildRound(Path out, float x, float y, float s) {
        out.reset();
        float cx = x + 0.5f * s, cy = y + 0.55f * s;
        out.addCircle(cx, cy, 0.30f * s, Path.Direction.CW);
        out.addCircle(cx, cy, 0.18f * s, Path.Direction.CCW);
        out.addRect(x + 0.42f * s, y + 0.84f * s, x + 0.58f * s, y + s, Path.Direction.CW);
        out.addRect(x + 0.44f * s, y + 0.18f * s, x + 0.56f * s, y + 0.30f * s, Path.Direction.CW);
        out.moveTo(x + 0.28f * s, y + 0.20f * s);
        out.lineTo(x + 0.50f * s, y - 0.04f * s);
        out.lineTo(x + 0.72f * s, y + 0.20f * s);
        out.close();
    }

    private static final java.util.regex.Pattern EXIT_RE = java.util.regex.Pattern.compile(
            "\\b(?:(\\d{1,2})(?:st|nd|rd|th)|(first|second|third|fourth|fifth|sixth))\\s+exit\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private String exitFor = null; private int exitCached;

    /** "At the roundabout, take the 2nd exit onto X" -> 2, else 0. Cached per instruction. */
    private int exitNumber(String instr) {
        if (instr == null) return 0;
        if (instr.equals(exitFor)) return exitCached;
        int n = 0;
        java.util.regex.Matcher m = EXIT_RE.matcher(instr);
        if (m.find()) {
            if (m.group(1) != null) n = Integer.parseInt(m.group(1));
            else switch (m.group(2).toLowerCase(Locale.US)) {
                case "first": n = 1; break; case "second": n = 2; break; case "third": n = 3; break;
                case "fourth": n = 4; break; case "fifth": n = 5; break; default: n = 6;
            }
        }
        exitFor = instr; exitCached = n;
        return n;
    }

    /** 10 m steps below 1 km, untouched above. */
    static int round10(int m) { return m >= 1000 ? m : ((m + 5) / 10) * 10; }

    private void drawTurnCircle(Canvas c, NavState.Nav nav) {
        final float r = OH * C_R, cx = OW * C_X, cy = OH - r - OH * C_GAP;
        c.drawCircle(cx, cy, r, pDisc);
        c.drawCircle(cx, cy, r, pRing);

        boolean arrive = "arrive".equals(nav.kind);
        boolean hasDist = nav.turnMeters > 0;
        int m = round10(liveTurnMeters(nav));     // GPS-interpolated distance to the turn
        float prog = hasDist ? 1f - Math.max(0f, Math.min(1f, m / TURN_FULL_M)) : 1f;
        String k = nav.kind == null ? "" : nav.kind;
        Path arrow = k.equals("uturn") ? arrowU : k.equals("roundabout") ? arrowO
                : (k.equals("straight") || k.equals("merge") || arrive) ? arrowS
                : k.contains("left") ? arrowL : arrowR;

        c.drawPath(arrow, pArrowDim);

        if (prog > 0f) {
            float s = r * 1.2f, ax = cx - s / 2f, ay = cy - s * 0.75f;
            int sc = c.save();
            try {
                c.clipRect(ax, ay + s * (1f - prog), ax + s, ay + s);
                c.drawPath(arrow, pArrowFill);
            } finally {
                c.restoreToCount(sc);
            }
        }

        if (k.equals("roundabout")) {
            int ex = exitNumber(nav.instruction);
            if (ex > 0) {
                float s = r * 1.2f, ay = cy - s * 0.75f;
                pText.setTextSize(r * 0.24f);
                c.drawText(String.valueOf(ex), cx, ay + s * 0.55f + r * 0.08f, pText);
            }
        }

        if (hasDist) {
            if (m != cachedMeters) {
                cachedMeters = m;
                cachedDist = m < 10 ? "Now" : m >= 1000
                        ? String.format(Locale.US, "%.1f km", m / 1000f)
                        : m + " m";
            }
            pText.setTextSize(r * 0.28f);
            c.drawText(cachedDist, cx, cy + r * 0.72f, pText);
        }
    }

    private static String fit(String s, Paint p, float w) {
        if (s == null) return "";
        int n = p.breakText(s, true, w, null);
        return n >= s.length() ? s : s.substring(0, Math.max(0, n - 1)) + "…";
    }

    /**
     * Popup sits flush on top of the dash's gold band (the band itself is drawn by the dash,
     * outside this video frame). Priority: ringing > call connected (8s) > message (8s).
     * Ringing stays until answered/rejected: joystick Up (or select) = answer, Down = reject.
     */
    private Bitmap coverBmp; private byte[] coverSrc;
    private Bitmap cover() {
        byte[] j = artJpeg;
        if (j == null) { coverBmp = null; coverSrc = null; return null; }
        if (j != coverSrc) {
            coverSrc = j;
            try { coverBmp = BitmapFactory.decodeByteArray(j, 0, j.length); } catch (Exception e) { coverBmp = null; }
        }
        return coverBmp;
    }

    private void drawPopup(Canvas c) {
        String label, line1, line2 = "", hintL = null, hintR = null;
        boolean music = false;
        long nowR = SystemClock.elapsedRealtime();
        int phase = callPhase;
        if (phase == 1) {
            label = "Incoming Call"; line1 = callerLabel(); hintL = "\u25B2 Answer"; hintR = "\u25BC Reject";
        } else if (phase == 2 && System.currentTimeMillis() - callStart < POPUP_MS) {
            label = "Call Connected"; line1 = callerLabel() + " \u00B7 " + duration(); hintR = "\u25BC End call";
        } else if (phase == 0 && notifTime > 0 && nowR - notifTime < POPUP_MS) {
            music = notifMusic;
            label = notifTitle.isEmpty() ? "Notification" : notifTitle; line1 = notifText; line2 = notifSub;
        } else return;

        // Look of the official dash cards (Low Fuel / Remove Waypoint): white card, gold hairlines top and
        // bottom, centred dark text. It sits right of the turn circle; Now Playing shows the album cover.
        boolean buttons = hintL != null || hintR != null;
        Bitmap cv = music ? cover() : (phase == 1 || phase == 2) ? callerPhoto : null;
        boolean rows3 = !line2.isEmpty() || cv != null;
        float r = OH * C_R, circleCy = OH - r - OH * C_GAP;
        float left = OW * C_X + r + OW * 0.03f, right = OW - OW * 0.07f;
        float h = OH * (buttons ? 0.46f : rows3 ? 0.44f : 0.34f);
        float top = Math.max(OH * 0.10f, circleCy - h / 2f), bottom = top + h;
        float inset = OW * 0.025f;

        c.drawRoundRect(left, top, right, bottom, 6, 6, pPopBg);
        c.drawRect(left + inset, top + h * 0.08f, right - inset, top + h * 0.08f + 2.5f, pGold);
        c.drawRect(left + inset, bottom - h * 0.08f - 2.5f, right - inset, bottom - h * 0.08f, pGold);

        float textLeft = left + inset;
        if (cv != null) {
            float cs = h * (buttons ? 0.50f : 0.62f), cl = left + inset * 1.4f, ct = buttons ? top + h * 0.17f : top + (h - cs) / 2f;
            c.drawRect(cl - 2, ct - 2, cl + cs + 2, ct + cs + 2, pGold);
            c.drawBitmap(cv, null, new RectF(cl, ct, cl + cs, ct + cs), null);
            textLeft = cl + cs + inset;
        }
        float cx = (textLeft + right - inset) / 2f, maxW = right - inset - textLeft;

        pPop.setTextAlign(Paint.Align.CENTER);
        pPop.setColor(0xFF1B1B1B);
        pPop.setTextSize(OH * 0.060f);
        c.drawText(fit(label, pPop, maxW), cx, top + h * ((buttons || rows3) ? 0.30f : 0.38f), pPop);
        pPop.setTextSize(OH * 0.076f);
        c.drawText(fit(line1, pPop, maxW), cx, top + h * (buttons ? 0.55f : rows3 ? 0.55f : 0.72f), pPop);
        if (!line2.isEmpty()) {
            pPop.setColor(0xFF555555); pPop.setTextSize(OH * 0.058f);
            c.drawText(fit(line2, pPop, maxW), cx, top + h * 0.76f, pPop);
            pPop.setColor(0xFF1B1B1B);
        }

        if (buttons) {
            pPop.setTextSize(OH * 0.06f);
            float hy = bottom - h * 0.20f, q = (right - inset - textLeft) / 4f;
            if (hintL != null) {
                float tx = textLeft + q;                   // the default choice is underlined
                c.drawText(hintL, tx, hy, pPop);
                float w = pPop.measureText(hintL) / 2f;
                c.drawRect(tx - w, hy + 4, tx + w, hy + 6.5f, pGold);
            }
            if (hintR != null) c.drawText(hintR, hintL != null ? right - inset - q : (textLeft + right - inset) / 2f, hy, pPop);
        }
        pPop.setTextAlign(Paint.Align.LEFT);
    }

    /** The map can freeze while Maps waits for a position: tell the rider instead of letting them follow a stale map. */
    private void drawGpsWarning(Canvas c) {
        float w = OW * 0.50f, h = OH * 0.22f, left = (OW - w) / 2f, top = OH * 0.10f;
        c.drawRoundRect(left, top, left + w, top + h, 6, 6, pPopBg);
        c.drawRect(left + 8, top + h * 0.10f, left + w - 8, top + h * 0.10f + 2.5f, pGold);
        c.drawRect(left + 8, top + h * 0.90f - 2.5f, left + w - 8, top + h * 0.90f, pGold);
        pPop.setTextAlign(Paint.Align.CENTER);
        pPop.setColor(0xFFC62828); pPop.setTextSize(OH * 0.075f);
        c.drawText("GPS lost", left + w / 2f, top + h * 0.52f, pPop);
        pPop.setColor(0xFF444444); pPop.setTextSize(OH * 0.050f);
        c.drawText("map may be out of date", left + w / 2f, top + h * 0.78f, pPop);
        pPop.setTextAlign(Paint.Align.LEFT);
    }

    private void paintFrame(Canvas c, Bitmap frame, NavState.Nav nav, Overlay overlay, Paint filter, Rect dst) {
        c.drawColor(Color.BLACK);
        initPaints();
        NavState.Nav nv = nav;
        boolean fake = BuildConfig.DEBUG && SystemClock.elapsedRealtime() < fakeNavUntil;
        if (fake) nv = fakeNavNow();
        if (fake || (mapsOnDash && nav.active() && frame != null)) {
            if (frame != null) c.drawBitmap(frame, cropRect, dst, filter);   // Google Maps layer, aspect untouched
            else c.drawColor(0xFF39424A);
            if (!settings.dashTurnCircle()) drawTurnCircle(c, nv);   // dash draws its own circle when that setting is on
            overlay.drawEtaChip(c, nv);                               // small ETA chip, bottom right
            if (settings.rpmBar()) overlay.drawRpm(c, currentRpm(), settings.rpmMax(), settings.rpmRedline(), mapDark);
            if (gpsLost) drawGpsWarning(c);
            drawPopup(c);
        } else {
            overlay.drawIdle(c, wallpaper(), clock(), mapsOnDash ? "Navigation ended" : "Start navigation in Google Maps");
            drawPopup(c); // calls still show even when no navigation is running
        }
        overlay.drawUi(c, menuOpen ? menuItems() : null, menuSel, badgeText(), hintText());
    }

    static String clock() { return new SimpleDateFormat("h:mm a", Locale.US).format(new Date()); }
    private Bitmap wallpaper() {
        if (!settings.wallpaper()) return null;
        File f = new File(getFilesDir(), "wallpaper.png");
        if (!f.exists()) return null;
        if (f.lastModified() != wallpaperStamp) { wallpaper = BitmapFactory.decodeFile(f.getPath()); wallpaperStamp = f.lastModified(); }
        return wallpaper;
    }

    // Menu with sub-menus: Home (or Left) always gets you back. Actions keep the menu open, so a press can never fall through to the
    // main-screen music keys; after the menu closes those keys stay off for 3 s.
    private volatile int menuLevel;                 // 0 main, 1 music, 2 display
    private volatile long baseGuardUntil;
    private String[] menuItems() {
        switch (menuLevel) {
            case 1: return new String[]{"Play / Pause", "Next song", "Previous song", "Volume up", "Volume down", "\u25C0 Back"};
            case 2: return new String[]{"Map quality: " + latencyLabel(latencyMode), "Phone screen: toggle", "Power button: " + (sleepMode ? "sleep" : "panel off"), "\u25C0 Back"};
            default: return new String[]{"Music \u25B8", "Display \u25B8", "Continue next stop", "Popups: " + (msgPopups ? "on" : "off"), "Exit navigation", "Home"};
        }
    }
    private void closeMenu() { menuOpen = false; menuLevel = 0; menuSel = 0; baseGuardUntil = SystemClock.elapsedRealtime() + 3000; }

    static final int UP = 0x06, CALL_DOWN = 0x07, NEXT = 0x09, PREV = 0x0A, RIGHT = 0x13, LEFT = 0x14, DOWN = 0x15;

    private volatile boolean menuOpen; private volatile int menuSel; private volatile long menuAt, lastDownAt, badgeUntil, hintUntil;
    private volatile String badge = "";
    private int lastDir = -1; private long lastDirAt;

    private String badgeText() { return SystemClock.elapsedRealtime() < badgeUntil ? badge : null; }
    private String hintText() { return SystemClock.elapsedRealtime() < hintUntil ? "▼ again: menu" : null; }
    private void badge(String b) { badge = b; badgeUntil = SystemClock.elapsedRealtime() + 1500; }

    static String joyName(int code) {
        switch (code) {
            case 0x05: return "DOWN";
            case 0x06: return "UP";
            case 0x12: return "CENTER (Select)";
            case 0x07: return "DOWN (call)";
            case 0x09: return "RIGHT (music: next)";
            case 0x0A: return "LEFT (music: previous)";
            case 0x13: return "RIGHT";
            case 0x14: return "LEFT";
            case 0x15: return "DOWN (alt)";
            default: return String.format(Locale.US, "code 0x%02X", code);
        }
    }

    private boolean ghost(int code) {
        long now = SystemClock.elapsedRealtime();
        boolean isDir = code == RIGHT || code == LEFT || code == DOWN || code == 0x05 || code == 0x06;
        if (!isDir) return false;
        if (lastDir != -1 && code != lastDir && now - lastDirAt < settings.ghostMs()) return true;
        lastDir = code; lastDirAt = now;
        return false;
    }

    // The same physical press arrives under different codes depending on what the dash is showing
    // (your logs: DOWN 0x05 / DOWN (alt) 0x15 / DOWN (call) 0x07, RIGHT 0x13 / music 0x09, LEFT 0x14 / music 0x0A).
    static final int D_UP = 1, D_DOWN = 2, D_LEFT = 3, D_RIGHT = 4, D_CENTER = 5;
    static int dir(int code) {
        switch (code) {
            case 0x06: return D_UP;
            case 0x05: case 0x15: case 0x07: return D_DOWN;
            case 0x14: case 0x0A: return D_LEFT;
            case 0x13: case 0x09: return D_RIGHT;
            case 0x12: return D_CENTER;
            default: return 0;       // e.g. 0x0B arrives when the link comes up: not a button
        }
    }

    private void button(int code) {
        lastJoystick = joyName(code) + " · " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        IDashHelper hp = helper; if (hp == null) return;
        RideLog.add("joystick " + joyName(code));
        if (ghost(code)) { RideLog.add("joystick ignored as ghost press"); return; }
        long now = SystemClock.elapsedRealtime();
        int d = dir(code);
        if (d == 0) return;
        if (now < dashUiUntil && !menuOpen && callPhase == 0) {          // the dash is showing its contact / message lists: these presses are for it
            dashUiUntil = now + 15_000;
            RideLog.add("joystick left to the dash screen");
            return;
        }
        boolean up = d == D_UP, down = d == D_DOWN, left = d == D_LEFT, right = d == D_RIGHT, centre = d == D_CENTER;

        try {
            if (callPhase == 1 && (right || centre || up)) { hp.key(79); badge("Answered"); }        // README: Up = answer
            else if (callPhase != 0 && down) { hp.key(6); badge(callPhase == 1 ? "Rejected" : "Call ended"); }
            else if (menuOpen) {
                menuAt = now;
                badge(joyName(code));                                    // which button arrived, in the menu header
                int n = menuItems().length;
                if (down) menuSel = (menuSel + 1) % n;
                else if (up) menuSel = (menuSel + n - 1) % n;
                else if (right || centre) menuAction(menuSel);
                else if (left) { if (menuLevel != 0) { menuLevel = 0; menuSel = 0; } else closeMenu(); }   // Left = back / home
            // base screen (no menu): music keys work directly
            } else if (right && musicOn() && now > baseGuardUntil) { hp.mediaAction(1); badge("Next song");
            } else if (left && musicOn() && now > baseGuardUntil) { hp.mediaAction(2); badge("Previous song");
            } else if (up && musicOn() && now > baseGuardUntil) { volume(+1);
            } else if (down) {
                if (now - lastDownAt < 2500) { ui.removeCallbacks(volDownLater); menuOpen = true; menuLevel = 0; menuSel = 0; menuAt = now; hintUntil = 0; lastDownAt = 0; }
                else { lastDownAt = now; hintUntil = now + 2500; if (musicOn() && now > baseGuardUntil) ui.postDelayed(volDownLater, 600); }   // single Down = volume down, Down,Down = menu
            }
            if (!menuOpen && badgeText() == null && hintText() == null) badge("Joystick: " + joyName(code));
        } catch (RemoteException ignored) {}
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable volDownLater = () -> volume(-1);
    private boolean musicOn() { return music != null; }

    private void volume(int dir) {
        android.media.AudioManager am = getSystemService(android.media.AudioManager.class);
        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                dir > 0 ? android.media.AudioManager.ADJUST_RAISE : android.media.AudioManager.ADJUST_LOWER, 0);
        badge("Volume " + am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) + "/" + am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
    }

    private void menuAction(int i) {
        IDashHelper hp = helper;
        menuAt = SystemClock.elapsedRealtime();
        try {
            if (menuLevel == 1) {
                switch (i) {
                    case 0: if (hp != null) hp.mediaAction(3); badge("Play / pause"); break;
                    case 1: if (hp != null) hp.mediaAction(1); badge("Next song"); break;
                    case 2: if (hp != null) hp.mediaAction(2); badge("Previous song"); break;
                    case 3: volume(+1); break;
                    case 4: volume(-1); break;
                    default: menuLevel = 0; menuSel = 0; break;
                }
            } else if (menuLevel == 2) {
                switch (i) {
                    case 0: applyLatencyMode((latencyMode + 1) % 3, true); break;
                    case 1: riderDark = !panelOff; updatePhoneScreen(); badge(riderDark ? "Phone screen off" : "Phone screen on"); break;
                    case 2:
                        sleepMode = !sleepMode;
                        getSharedPreferences("dash_perf", MODE_PRIVATE).edit().putBoolean("screen_sleep_v2", sleepMode).apply();
                        badge(sleepMode ? "Power: phone sleeps" : "Power: panel off"); break;
                    default: menuLevel = 0; menuSel = 1; break;
                }
            } else {
                switch (i) {
                    case 0: menuLevel = 1; menuSel = 0; break;
                    case 1: menuLevel = 2; menuSel = 0; break;
                    case 2: badge("Continuing\u2026"); new Thread(this::pressContinue, "dash-continue").start(); break;
                    case 3:
                        msgPopups = !msgPopups;
                        getSharedPreferences("dash_perf", MODE_PRIVATE).edit().putBoolean("msg_popups", msgPopups).apply();
                        badge(msgPopups ? "Popups on" : "Popups off"); break;
                    case 4: closeMenu(); giveBack(); running = false; break;
                    default: closeMenu(); break;       // Home
                }
            }
        } catch (Exception ignored) {}
    }

    private void feedLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            long t = SystemClock.elapsedRealtime();
            feedOnce();
            long period = (callPhase != 0 || SystemClock.elapsedRealtime() < strayUntil) ? FEED_CALL_MS : FEED_MS;
            SystemClock.sleep(Math.max(100, period - (SystemClock.elapsedRealtime() - t)));
        }
    }

    private void feedOnce() {
        IDashHelper hp = helper; if (hp == null) return;
        Bundle b; long f0 = SystemClock.elapsedRealtime();
        try { b = hp.feed(); } catch (Exception e) { Log.w(TAG, "feed", e); return; }
        feedMs = SystemClock.elapsedRealtime() - f0;
        NavState.update(b);
        long now = SystemClock.elapsedRealtime();
        boolean arriving = NavState.current.active() && "arrive".equals(NavState.current.kind);
        if (arriving) { if (arrivedAt == 0) arrivedAt = now; } else arrivedAt = 0;
        boolean nav = NavState.current.active() && !(arriving && now - arrivedAt > 45_000);
        if (displayId >= 0 && running && feeder != null) {
            if (nav && !mapsOnDash && !movingMaps) new Thread(this::takeOver, "dash-takeover").start();
            if (nav && NavState.current.leftM >= 0) lastLeftM = NavState.current.leftM;
            if (!nav && mapsOnDash && !movingMaps) {
                boolean stop = lastLeftM > 300;                  // route not finished: probably an intermediate stop, Maps waits for "Continue"
                if (navLostAt == 0) {
                    navLostAt = now; continueTries = 0;
                    RideLog.add("navigation info gone (" + (stop ? "route not finished, waiting at a stop" : "arrived") + ")");
                } else if (stop && continueTries < 20 && now - navLostAt > 3_000 && now - lastContinueTry > 8_000) {
                    lastContinueTry = now; continueTries++;
                    new Thread(this::pressContinue, "dash-continue").start();
                }
                if (navLostAt != 0 && now - navLostAt > (stop ? 180_000 : 20_000)) new Thread(this::giveBack, "dash-giveback").start();
            } else if (nav) { if (navLostAt != 0) RideLog.add("navigation continues"); navLostAt = 0; }
        }
        call(b);
        // An incoming call can open the phone's call screen on the hidden display and cover the map: send it back to the phone.
        if (displayId >= 0 && mapsOnDash && !movingMaps) {
            if (callPhase != 0) strayUntil = now + 8000;
            if (now < strayUntil && now - lastStrayCheck > 700) {
                lastStrayCheck = now;
                try {
                    String moved = hp.evictStray(displayId);
                    if (!moved.isEmpty()) {
                        RideLog.add("call screen was on the dash: moved back to the phone");
                        resumeMaps(hp); Encoder ek = enc; if (ek != null) ek.keyframe();
                    }
                } catch (RemoteException ignored) {}
            }
        }
        messages(b);
        DashLists dls = lists; if (dls != null) dls.refreshSms(link, now);
        String pkg = b.getString("mediaPkg");
        music = pkg == null ? null : new DashProtocol.Media(b.getString("song", ""), b.getString("album", ""), b.getString("artist", ""), b.getBoolean("playing"));
        byte[] na = b.getByteArray("art");
        if (na != null) artJpeg = na;
        if (b.getBoolean("artClear") || pkg == null) artJpeg = null;
        DashLink la = link;
        if (la != null) la.setArt(artJpeg);                     // deduplicated inside; resent after a reconnect
        DashProtocol.Media nm = music;
        String songKey = nm == null ? "" : nm.title + "|" + nm.artist;
        if (!songKey.equals(lastSong)) {
            if (lastSong != null && nm != null && nm.playing && !nm.title.isEmpty() && msgPopups && callPhase == 0) {
                notifTitle = "Now Playing"; notifText = clip(nm.title, 60); notifSub = clip(nm.artist, 60); notifMusic = true;
                notifTime = SystemClock.elapsedRealtime();
            }
            lastSong = songKey;
            if (nm != null) RideLog.add("music: title " + nm.title.length() + " chars, artist " + nm.artist.length() + ", album " + nm.album.length() + ", cover " + (artJpeg != null) + ", playing " + nm.playing);
        }
        pushBand();
        DashLink l = link;
        if (l != null) l.setGps(now - lastFix < 5000, heading);
    }

    private void pushBand() {
        DashLink l = link; if (l == null) return;
        String time = clock().toUpperCase(Locale.US);
        if (callPhase != 0) {
            String what = callPhase == 1 ? "Incoming call" : "Call " + duration();
            l.setMedia(new DashProtocol.Media(callerLabel(), what, what, true));
            l.setCaller(callPhase == 1 ? callerLabel() : null);
        } else {
            l.setCaller(null);
            DashProtocol.Media m = music;
            String albumSlot = m == null ? "" : m.album;
            NavState.Nav n = NavState.current;
            String hh = mapsOnDash && n.active() ? NavText.hhmm(n.arrive) : null;
            if (hh != null) {                         // the music widget hides the route card: the album line carries the ETA
                int h = Integer.parseInt(hh.substring(0, 2)), mi = Integer.parseInt(hh.substring(2));
                albumSlot = String.format(Locale.US, "ETA %d:%02d %s", h % 12 == 0 ? 12 : h % 12, mi, h < 12 ? "AM" : "PM");
            }
            // title and artist go out unchanged (earlier builds replaced them with the clock)
            l.setMedia(m == null ? null : new DashProtocol.Media(m.title, albumSlot, m.artist, m.playing));
        }
    }

    static boolean looksLikeNumber(String s) { return s != null && s.replaceAll("[\\s()+-]", "").matches("\\d{5,}"); }

    private final java.util.Map<String, String> names = new java.util.HashMap<>();
    private String contactName(String number) {
        if (names.containsKey(number)) return names.get(number);
        String name = null;
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            Uri u = Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
            try (android.database.Cursor c = getContentResolver().query(u, new String[]{android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Exception e) { Log.w(TAG, "contact lookup", e); }
        }
        names.put(number, name);
        return name;
    }

    /** Contact photo for the call card (needs the contacts permission). */
    private Bitmap loadPhoto(String key) {
        if (key.isEmpty() || checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null;
        try {
            boolean num = looksLikeNumber(key);
            Uri u = Uri.withAppendedPath(num ? android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI : android.provider.ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(key));
            String col = num ? android.provider.ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI : android.provider.ContactsContract.Contacts.PHOTO_THUMBNAIL_URI;
            try (android.database.Cursor c = getContentResolver().query(u, new String[]{col}, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getString(0) != null) {
                    try (InputStream in = getContentResolver().openInputStream(Uri.parse(c.getString(0)))) { return BitmapFactory.decodeStream(in); }
                }
            }
        } catch (Exception e) { Log.w(TAG, "contact photo", e); }
        return null;
    }

    private String callerLabel() { return caller.isEmpty() ? "Unknown caller" : caller; }
    private String duration() {
        long s = Math.max(0, (System.currentTimeMillis() - callStart) / 1000);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private void call(Bundle b) {
        int st = b.getInt("callState");
        long now = System.currentTimeMillis();
        if (now < fakeRingUntil) st = 1; else if (now < fakeCallUntil) st = 2;
        int mode = getSystemService(android.media.AudioManager.class).getMode();
        int phase = (st == 1 || mode == android.media.AudioManager.MODE_RINGTONE) ? 1
                : (st == 2 || mode == android.media.AudioManager.MODE_IN_CALL || mode == android.media.AudioManager.MODE_IN_COMMUNICATION) ? 2 : 0;
        String who = b.getString("caller", "");
        if (who.isEmpty()) who = b.getString("number", "");
        if (who.isEmpty() && phase != 0 && SystemClock.elapsedRealtime() - listenerCallerAt < 60_000) who = listenerCaller;
        String rawWho = who;
        if (looksLikeNumber(who)) { String name = contactName(who); if (name != null) who = name; }
        if (!who.isEmpty()) {
            caller = who;
            if (!rawWho.equals(photoKey)) { photoKey = rawWho; callerPhoto = loadPhoto(rawWho); }
        }
        if (phase == 2 && callPhase != 2) callStart = now;
        if (phase == 0) { caller = ""; names.clear(); callerPhoto = null; photoKey = ""; }
        boolean changed = phase != callPhase;
        if (changed) RideLog.add("call: " + (phase == 1 ? "ringing" : phase == 2 ? "in call" : "ended") + " (phone state " + st + ", audio mode " + mode + ", name " + (caller.isEmpty() ? "unknown" : "known") + ")");
        callPhase = phase;
        if (changed) updatePhoneScreen();
    }

    private void updatePhoneScreen() {
        boolean dark = running && riderDark && callPhase == 0;
        if (dark != panelOff) panel(!dark);
    }

    private void panel(boolean on) {
        IDashHelper hp = helper; if (hp == null) return;
        try { if (hp.setPanel(on)) panelOff = !on; } catch (RemoteException ignored) {}
    }

    private void watchPowerButton() {
        phoneDisplay = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override public void onDisplayChanged(int id) {
                if (id != Display.DEFAULT_DISPLAY || !running) return;
                Display d = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
                int st = d == null ? Display.STATE_UNKNOWN : d.getState();
                if (st == Display.STATE_OFF || st == Display.STATE_DOZE || st == Display.STATE_DOZE_SUSPEND) powerPressed();
            }
        };
        getSystemService(DisplayManager.class).registerDisplayListener(phoneDisplay, new Handler(Looper.getMainLooper()));
        screenOff = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) { powerPressed(); } };
        registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    }

    private void powerPressed() {
        long now = SystemClock.elapsedRealtime();
        if (!running || now - lastPowerAt < 1500) return;
        lastPowerAt = now;
        if (sleepMode) { RideLog.add("power button: phone sleeps normally"); return; }
        final boolean wasDark = panelOff;
        new Thread(() -> {
            IDashHelper hp = helper; if (hp == null) return;
            try { hp.key(224); } catch (RemoteException ignored) {}
            SystemClock.sleep(300);
            if (wasDark) { riderDark = false; panelOff = false; }
            else { riderDark = true; updatePhoneScreen(); }
            RideLog.add("power button: " + (wasDark ? "panel back on" : "panel off, phone kept awake"));
            SystemClock.sleep(700);
            IDashHelper h2 = helper;
            if (h2 != null && mapsOnDash) resumeMaps(h2);          // Maps may have been paused while the screen was off
            Encoder e2 = enc; if (e2 != null) e2.keyframe();
        }, "dash-power").start();
    }

    private android.location.LocationListener gps;
    private android.location.GnssStatus.Callback gnss;
    private volatile long gpsLostAt, lastBuzz; private volatile int kickStage;

    /** Three short pulses: GPS is lost (works with the phone in a pocket). */
    private void buzz() {
        try { getSystemService(VibratorManager.class).getDefaultVibrator().vibrate(VibrationEffect.createWaveform(new long[]{0, 250, 150, 250, 150, 250}, -1)); }
        catch (Exception ignored) {}
    }

    /** GPS stays silent: restart our own request and ask the helper to refresh the chip's data (level 2: switch location off and on). */
    private void kickGps(final int level) {
        new Thread(() -> {
            try {
                android.location.LocationManager lm = getSystemService(android.location.LocationManager.class);
                if (gps != null) { lm.removeUpdates(gps); lm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 1000, 0, gps, Looper.getMainLooper()); }
                IDashHelper hp = helper;
                String r = hp == null ? "no helper" : hp.gpsKick(level);
                RideLog.add("gps recovery step " + level + ": " + r);
            } catch (Exception e) { RideLog.add("gps recovery step " + level + " failed: " + e); }
        }, "dash-gps-kick").start();
    }

    private volatile float lastAccuracy = -1; private volatile int satsUsed, satsSeen; private volatile boolean gpsLost;
    /** What the phone's screen is really doing, for the log. */
    private String screenLabel() {
        if (panelOff) return "off (panel)";
        android.view.Display d = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        return d != null && d.getState() != Display.STATE_ON ? "off (sleep)" : "on";
    }

    private String gpsInfo() {
        long age = lastFix == 0 ? -1 : (SystemClock.elapsedRealtime() - lastFix) / 1000;
        PowerManager pm = getSystemService(PowerManager.class);
        Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int plug = bi == null ? 0 : bi.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
        int lvl = bi == null ? -1 : bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
        String charge = plug == 0 ? "not charging" : (plug & android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 ? "WIRELESS charging"
                : (plug & android.os.BatteryManager.BATTERY_PLUGGED_AC) != 0 ? "AC charging" : "USB charging";
        return String.format(Locale.US, "gps age %d s, accuracy %.0f m, satellites %d/%d, battery saver %s, location mode %d, %s, battery %d%%", age, lastAccuracy, satsUsed, satsSeen,
                pm.isPowerSaveMode() ? "ON" : "off", pm.getLocationPowerSaveMode(), charge, lvl);
    }
    private volatile long lastFix; private volatile int heading;
    private volatile double travelled;                 // metres moved since start, from GPS
    private android.location.Location prevLoc;

    // Maps only publishes a rounded distance ("130 m") a few times per turn. Between updates we subtract
    // the GPS distance travelled, and snap back to Maps' value whenever it publishes a new one.
    private String liveKey = ""; private int liveBase; private double liveTravel0;
    private synchronized int liveTurnMeters(NavState.Nav n) {
        if (n.turnMeters <= 0) { liveKey = ""; return 0; }
        String key = n.instruction + "|" + n.turnDist;
        if (!key.equals(liveKey)) { liveKey = key; liveBase = n.turnMeters; liveTravel0 = travelled; }
        if (SystemClock.elapsedRealtime() - lastFix > 5000) return n.turnMeters;   // no GPS: raw Maps value
        return Math.max(0, (int) Math.round(liveBase - (travelled - liveTravel0)));
    }
    private void startGps() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        gps = loc -> {
            lastFix = SystemClock.elapsedRealtime(); lastAccuracy = loc.getAccuracy();
            if (loc.hasBearing() && loc.hasSpeed() && loc.getSpeed() > 1.5f) heading = Math.round(loc.getBearing());
            speedKmh = loc.hasSpeed() ? loc.getSpeed() * 3.6f : 0;
            android.location.Location p = prevLoc; prevLoc = loc;
            if (p != null && loc.getAccuracy() <= 30f && loc.hasSpeed() && loc.getSpeed() > 0.8f) {
                float d = p.distanceTo(loc);
                float dt = (loc.getElapsedRealtimeNanos() - p.getElapsedRealtimeNanos()) / 1e9f;
                if (dt > 0 && d <= 70f * dt + 5f) travelled += d;   // ignore GPS jumps
            }
        };
        try { getSystemService(android.location.LocationManager.class).requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 1000, 0, gps, Looper.getMainLooper()); }
        catch (Exception e) { Log.w(TAG, "gps", e); }
        try {                                                   // how many satellites are really used: tells weak signal from a software problem
            gnss = new android.location.GnssStatus.Callback() {
                @Override public void onSatelliteStatusChanged(android.location.GnssStatus st) {
                    int used = 0;
                    for (int i = 0; i < st.getSatelliteCount(); i++) if (st.usedInFix(i)) used++;
                    satsUsed = used; satsSeen = st.getSatelliteCount();
                }
            };
            getSystemService(android.location.LocationManager.class).registerGnssStatusCallback(getMainExecutor(), gnss);
        } catch (Exception e) { Log.w(TAG, "gnss", e); }
    }

    private void fakeCall(String name) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("testcall", "Test call", NotificationManager.IMPORTANCE_LOW));
        nm.notify(77, new Notification.Builder(this, "testcall").setSmallIcon(android.R.drawable.sym_call_incoming).setContentTitle("Incoming call").setContentText(name).setCategory(Notification.CATEGORY_CALL).build());
        long now = System.currentTimeMillis();
        fakeRingUntil = now + 12_000; fakeCallUntil = now + 30_000;
        new Handler(Looper.getMainLooper()).postDelayed(() -> nm.cancel(77), 30_000);
    }

    // ---- debug-only test hooks (no bike needed) ----
    private volatile long fakeNavAt, fakeNavUntil; private volatile int fakeNavM; private volatile String fakeNavText = "";
    /** adb: --es fake_nav "Turn left onto Test Rd" --ei fake_m 400  (counts down 10 m/s; "off" cancels) */
    private void fakeNav(String text, int meters) {
        if (text == null || text.equals("off")) { fakeNavUntil = 0; return; }
        fakeNavText = text; fakeNavM = meters; fakeNavAt = SystemClock.elapsedRealtime();
        fakeNavUntil = fakeNavAt + meters * 100L + 4000;
    }
    private NavState.Nav fakeNavNow() {
        int m = Math.max(0, fakeNavM - (int) ((SystemClock.elapsedRealtime() - fakeNavAt) / 100));
        return NavState.parse(m + " m \u00b7 " + fakeNavText, "", "Arrive 11:48", 0, 5000, null);
    }
    /** adb: --es fake_msg "Sender|message text" */
    private void fakeMsg(String s) {
        if (s == null) return;
        String[] p = s.split("\\|", 2);
        notifTitle = clip(p[0], 40); notifText = p.length > 1 ? clip(p[1], 120) : ""; notifSub = ""; notifMusic = false;
        notifTime = SystemClock.elapsedRealtime();
    }

    private void stopAll() {
        running = false; active = false;
        ObdLink o = obd; obd = null; obdNow = null; linkNow = null; BikeProbe.running = false; if (o != null) o.stop();
        if (screenOff != null) { try { unregisterReceiver(screenOff); } catch (Exception ignored) {} screenOff = null; }
        if (phoneDisplay != null) { getSystemService(DisplayManager.class).unregisterDisplayListener(phoneDisplay); phoneDisplay = null; }
        if (gps != null) { try { getSystemService(android.location.LocationManager.class).removeUpdates(gps); } catch (Exception ignored) {} gps = null; }
        if (gnss != null) { try { getSystemService(android.location.LocationManager.class).unregisterGnssStatusCallback(gnss); } catch (Exception ignored) {} gnss = null; }
        try { if (helper != null) helper.release(); } catch (Exception ignored) {}
        try { Shizuku.unbindUserService(args, conn, true); } catch (Exception ignored) {}
        if (wake != null && wake.isHeld()) wake.release();
        if (cpuWake != null && cpuWake.isHeld()) cpuWake.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
    }

    private void fail(String s) { set(s); active = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }

    private void snapshot(Bitmap frame, Overlay ov, NavState.Nav nav) {
        try {
            Bitmap soft = frame == null ? null : frame.copy(Bitmap.Config.ARGB_8888, false);
            Bitmap b = Bitmap.createBitmap(OW, OH, Bitmap.Config.ARGB_8888);
            paintFrame(new Canvas(b), soft, nav, ov, new Paint(), new Rect(0, 0, OW, OH));
            File dir = getExternalFilesDir(null);
            try (FileOutputStream o = new FileOutputStream(new File(dir, "snap.png"))) { b.compress(Bitmap.CompressFormat.PNG, 100, o); }
        } catch (Exception e) { Log.e(TAG, "snapshot", e); }
    }

    private void set(String s) { status = s; Log.i(TAG, s); notifyStatus(); }

    private void notifyStatus() {
        try { getSystemService(NotificationManager.class).notify(1, note(status + (linkStatus.isEmpty() ? "" : " · " + linkStatus))); } catch (Exception ignored) {}
    }

    private Notification note(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("dash", "Dash connection", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, DashService.class).putExtra("stop", true), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "dash").setSmallIcon(android.R.drawable.ic_menu_mapmode).setContentTitle("Dash Nav 2").setContentText(text).setOngoing(true).setContentIntent(open).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }

    final class Encoder {
        final MediaCodec codec; final Surface surface;
        private final HandlerThread thread = new HandlerThread("dash-encoder");
        private volatile RideVideo rec, pending; private volatile MediaFormat outFormat;
        void rotate(RideVideo next) { pending = next; keyframe(); }
        RideVideo current() { return rec; }
        Encoder(VideoRtp rtp, RideVideo rec0) throws IOException {
            rec = rec0;
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, OW, OH);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, rateFor(FPS_START));
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS_MAX);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            f.setInteger(MediaFormat.KEY_LATENCY, 1);
            thread.start();
            MediaCodec mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            mc.setCallback(callback(rtp), new Handler(thread.getLooper()));
            try { mc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); }
            catch (Exception e) {
                mc.release(); mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                mc.setCallback(callback(rtp), new Handler(thread.getLooper()));
                f.removeKey(MediaFormat.KEY_BITRATE_MODE); f.removeKey(MediaFormat.KEY_LATENCY); f.removeKey(MediaFormat.KEY_PRIORITY);
                mc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            codec = mc;
            surface = codec.createInputSurface(); codec.start();
        }
        private MediaCodec.Callback callback(VideoRtp rtp) {
            return new MediaCodec.Callback() {
                @Override public void onInputBufferAvailable(MediaCodec c, int i) {}
                @Override public void onOutputBufferAvailable(MediaCodec c, int i, MediaCodec.BufferInfo info) {
                    try {
                        ByteBuffer b = c.getOutputBuffer(i);
                        byte[] d = new byte[info.size]; b.position(info.offset); b.get(d);
                        c.releaseOutputBuffer(i, false);
                        rtp.accessUnit(d, SystemClock.elapsedRealtime());
                        RideVideo nxt = pending;
                        if (nxt != null && (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 && outFormat != null) {
                            final RideVideo old = rec; pending = null; nxt.format(outFormat); rec = nxt;
                            if (old != null) new Thread(old::finish, "dash-video-close").start();
                        }
                        RideVideo r = rec; if (r != null) r.frame(d, info);
                    } catch (Exception e) { Log.w(TAG, "encoder out", e); }
                }
                @Override public void onError(MediaCodec c, MediaCodec.CodecException e) { Log.e(TAG, "encoder", e); }
                @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat f) { outFormat = f; RideVideo r = rec; if (r != null) r.format(f); }
            };
        }
        int rateFor(int fps) {
            if (latencyMode == 2) return Math.min(200_000, Math.max(95_000, fps * 20_000));
            // the official app streams about 450 kbps (your capture: 3.6 MB in 64 s)
            if (latencyMode == 1) return Math.min(450_000, Math.max(200_000, fps * 45_000));
            return Math.min(700_000, Math.max(300_000, fps * 60_000));
        }
        void bitrate(int fps) { try { Bundle b = new Bundle(); b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rateFor(fps)); codec.setParameters(b); } catch (Exception ignored) {} }
        void keyframe() { try { Bundle b = new Bundle(); b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0); codec.setParameters(b); } catch (Exception ignored) {} }
        void release() { try { codec.stop(); } catch (Exception ignored) {} codec.release(); thread.quitSafely(); }
    }
}
