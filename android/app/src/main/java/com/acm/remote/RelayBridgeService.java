package com.acm.remote;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RelayBridgeService extends Service {
    private static final String TAG = "RelayBridge";
    private static final String CH = "relay_ch";
    private static final String API = "https://acm-core.taila87b4f.ts.net/p/relay/api/collections";
    private static final int NOTE_ID = 9901;
    private static final int ALARM_REQ = 9902;
    private static final long POLL_INTERVAL = 3000;
    private static final long REGISTER_INTERVAL = 60000;
    private static final long ALARM_INTERVAL = 5 * 60 * 1000;

    private Handler handler;
    private ExecutorService executor;
    private volatile boolean running = false;
    private long startTime;

    private MediaPlayer mediaPlayer;
    private String currentAudioUrl = "";
    private boolean audioPlaying = false;

    private TextToSpeech tts;
    private boolean ttsReady = false;

    private boolean screenOn = true;
    private int batteryLevel = -1;
    private boolean charging = false;

    private String deviceId;
    private String phoneRecordId = null;

    private BroadcastReceiver screenReceiver;
    private BroadcastReceiver batteryReceiver;

    private PowerManager.WakeLock wakeLock;
    private SharedPreferences prefs;
    private int restartCount = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "relay-worker");
            t.setUncaughtExceptionHandler((th, ex) ->
                Log.e(TAG, "Worker thread crash: " + ex.getMessage()));
            return t;
        });
        startTime = SystemClock.elapsedRealtime();

        prefs = getSharedPreferences("relay_bridge", MODE_PRIVATE);
        restartCount = prefs.getInt("restart_count", 0) + 1;
        prefs.edit().putInt("restart_count", restartCount).apply();

        deviceId = (Build.MANUFACTURER + "_" + Build.MODEL)
            .toLowerCase().replace(" ", "_");

        createChannel();
        startForeground(NOTE_ID, buildNotification());

        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RelayBridge::Poll");
            wakeLock.acquire();
        } catch (Exception e) {
            Log.e(TAG, "WakeLock eroare: " + e.getMessage());
        }

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true;
                tts.setLanguage(new Locale("ro", "RO"));
                Log.i(TAG, "TTS initializat");
            }
        });

        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                        screenOn = true;
                    } else if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                        screenOn = false;
                    }
                } catch (Exception e) {
                    Log.e(TAG, "screenReceiver: " + e.getMessage());
                }
            }
        };
        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, screenFilter);

        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                    batteryLevel = (level * 100) / scale;
                    int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                    charging = plugged != 0;
                } catch (Exception e) {
                    Log.e(TAG, "batteryReceiver: " + e.getMessage());
                }
            }
        };
        registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));

        running = true;
        registerPhone();
        startPolling();
        startRegistering();
        scheduleAlarmRestart();
        Log.i(TAG, "Serviciu pornit, restart #" + restartCount);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) {
            running = true;
            registerPhone();
            startPolling();
            startRegistering();
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            Intent restartIntent = new Intent(this, RelayBridgeService.class);
            PendingIntent pi = PendingIntent.getService(this, ALARM_REQ + 1,
                restartIntent, PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 2000, pi);
        } catch (Exception e) {
            Log.e(TAG, "onTaskRemoved restart: " + e.getMessage());
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            Intent restartIntent = new Intent(this, RelayBridgeService.class);
            PendingIntent pi = PendingIntent.getService(this, ALARM_REQ + 2,
                restartIntent, PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 3000, pi);
        } catch (Exception e) {
            Log.e(TAG, "onDestroy restart: " + e.getMessage());
        }
        handler.removeCallbacksAndMessages(null);
        if (executor != null) { try { executor.shutdownNow(); } catch (Exception e) {} }
        if (screenReceiver != null) { try { unregisterReceiver(screenReceiver); } catch (Exception e) {} }
        if (batteryReceiver != null) { try { unregisterReceiver(batteryReceiver); } catch (Exception e) {} }
        if (mediaPlayer != null) { try { mediaPlayer.release(); } catch (Exception e) {} }
        if (tts != null) { try { tts.shutdown(); } catch (Exception e) {} }
        if (wakeLock != null && wakeLock.isHeld()) { try { wakeLock.release(); } catch (Exception e) {} }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---- HTTP helpers ----

    private String httpGet(String urlStr) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
                r.close();
                return sb.toString();
            }
            Log.w(TAG, "GET " + urlStr + " -> " + code);
        } catch (Exception e) {
            Log.w(TAG, "GET eroare: " + e.getMessage());
        }
        return null;
    }

    private String httpPost(String urlStr, String json) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(json.getBytes("UTF-8"));
            os.close();
            int code = conn.getResponseCode();
            BufferedReader r = new BufferedReader(new InputStreamReader(
                code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            if (code >= 200 && code < 300) return sb.toString();
            Log.w(TAG, "POST " + code + ": " + sb.toString());
        } catch (Exception e) {
            Log.w(TAG, "POST eroare: " + e.getMessage());
        }
        return null;
    }

    private String httpPatch(String urlStr, String json) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("PATCH");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(json.getBytes("UTF-8"));
            os.close();
            int code = conn.getResponseCode();
            BufferedReader r = new BufferedReader(new InputStreamReader(
                code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            if (code >= 200 && code < 300) return sb.toString();
            Log.w(TAG, "PATCH " + code + ": " + sb.toString());
        } catch (Exception e) {
            Log.w(TAG, "PATCH eroare: " + e.getMessage());
        }
        return null;
    }

    private String nowISO() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date());
    }

    // ---- Phone registration ----

    private void registerPhone() {
        ensureExecutor();
        executor.execute(() -> {
            try {
                String filter = URLEncoder.encode("(device_id='" + deviceId + "')", "UTF-8");
                String resp = httpGet(API + "/phones/records?filter=" + filter);
                if (resp == null) return;

                JSONObject body = new JSONObject(resp);
                JSONArray items = body.optJSONArray("items");
                JSONObject info = buildInfo();
                String model = Build.MANUFACTURER + " " + Build.MODEL;

                if (items != null && items.length() > 0) {
                    phoneRecordId = items.getJSONObject(0).getString("id");
                    JSONObject upd = new JSONObject();
                    upd.put("model", model);
                    upd.put("info", info);
                    upd.put("last_seen", nowISO());
                    httpPatch(API + "/phones/records/" + phoneRecordId, upd.toString());
                } else {
                    JSONObject create = new JSONObject();
                    create.put("device_id", deviceId);
                    create.put("model", model);
                    create.put("info", info);
                    create.put("last_seen", nowISO());
                    String res = httpPost(API + "/phones/records", create.toString());
                    if (res != null) {
                        phoneRecordId = new JSONObject(res).getString("id");
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "registerPhone: " + e.getMessage());
            } catch (Throwable t) {
                Log.e(TAG, "registerPhone FATAL: " + t.getMessage());
            }
        });
    }

    private JSONObject buildInfo() {
        JSONObject d = new JSONObject();
        try {
            d.put("model", Build.MODEL);
            d.put("manufacturer", Build.MANUFACTURER);
            d.put("android", Build.VERSION.RELEASE);
            d.put("sdk", Build.VERSION.SDK_INT);
            d.put("battery", batteryLevel);
            d.put("charging", charging);
            d.put("wifi", getWifiName());
            d.put("screen_on", screenOn);
            d.put("volume", getVolumePercent());
            d.put("audio_playing", audioPlaying);

            int screenW = 0, screenH = 0;
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    android.view.WindowManager wm =
                        (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
                    android.graphics.Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                    screenW = bounds.width();
                    screenH = bounds.height();
                } else {
                    android.graphics.Point sz = new android.graphics.Point();
                    android.view.WindowManager wm =
                        (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
                    wm.getDefaultDisplay().getRealSize(sz);
                    screenW = sz.x;
                    screenH = sz.y;
                }
            } catch (Exception e) {
                screenW = getResources().getDisplayMetrics().widthPixels;
                screenH = getResources().getDisplayMetrics().heightPixels;
            }
            d.put("screenWidth", screenW);
            d.put("screenHeight", screenH);

            long uptimeMin = (SystemClock.elapsedRealtime() - startTime) / 60000;
            d.put("uptime_minutes", uptimeMin);
            d.put("restart_count", restartCount);
            d.put("app", "acm-remote-v1");

            try {
                StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
                long availMB = (stat.getAvailableBlocksLong() * stat.getBlockSizeLong()) / (1024 * 1024);
                d.put("storage_available_mb", availMB);
            } catch (Exception e) {}
        } catch (Exception e) {}
        return d;
    }

    // ---- Periodic registration ----

    private void startRegistering() {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                try { registerPhone(); } catch (Exception e) {
                    Log.e(TAG, "Register loop: " + e.getMessage());
                } catch (Throwable t) {
                    Log.e(TAG, "Register loop FATAL: " + t.getMessage());
                }
                try { handler.postDelayed(this, REGISTER_INTERVAL); } catch (Exception e) {}
            }
        }, REGISTER_INTERVAL);
    }

    // ---- Command polling ----

    private void startPolling() {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                try { pollCommands(); } catch (Exception e) {
                    Log.e(TAG, "Poll loop: " + e.getMessage());
                } catch (Throwable t) {
                    Log.e(TAG, "Poll loop FATAL: " + t.getMessage());
                }
                try { handler.postDelayed(this, POLL_INTERVAL); } catch (Exception e) {}
            }
        }, POLL_INTERVAL);
    }

    private void ensureExecutor() {
        if (executor == null || executor.isShutdown() || executor.isTerminated()) {
            executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "relay-worker");
                t.setUncaughtExceptionHandler((th, ex) ->
                    Log.e(TAG, "Worker thread crash: " + ex.getMessage()));
                return t;
            });
        }
    }

    private void pollCommands() {
        ensureExecutor();
        executor.execute(() -> {
            try {
                String filter = URLEncoder.encode(
                    "(device_id='" + deviceId + "' && status='pending')", "UTF-8");
                String resp = httpGet(API + "/commands/records?filter=" + filter + "&sort=created");
                if (resp == null) return;

                JSONObject body = new JSONObject(resp);
                JSONArray items = body.optJSONArray("items");
                if (items == null || items.length() == 0) return;

                for (int i = 0; i < items.length(); i++) {
                    try {
                        JSONObject rec = items.getJSONObject(i);
                        String recId = rec.getString("id");
                        String cmd = rec.optString("cmd", "");
                        JSONObject params = rec.optJSONObject("params");
                        if (params == null) params = new JSONObject();

                        JSONObject upd = new JSONObject();
                        upd.put("status", "running");
                        httpPatch(API + "/commands/records/" + recId, upd.toString());

                        final String fCmd = cmd;
                        final JSONObject fParams = params;
                        final String fRecId = recId;
                        handler.post(() -> {
                            JSONObject result;
                            try {
                                result = executeCommand(fCmd, fParams);
                            } catch (Exception e) {
                                result = new JSONObject();
                                try { result.put("ok", false); result.put("error", "CRASH: " + e.getMessage()); } catch (Exception e2) {}
                            } catch (Throwable t) {
                                result = new JSONObject();
                                try { result.put("ok", false); result.put("error", "FATAL: " + t.getMessage()); } catch (Exception e2) {}
                            }
                            final JSONObject fResult = result;
                            try {
                                ensureExecutor();
                                executor.execute(() -> {
                                    try {
                                        JSONObject done = new JSONObject();
                                        done.put("status", "done");
                                        done.put("result", fResult);
                                        httpPatch(API + "/commands/records/" + fRecId, done.toString());
                                    } catch (Exception e) {
                                        Log.e(TAG, "update result: " + e.getMessage());
                                    }
                                });
                            } catch (Exception e) {
                                Log.e(TAG, "submit result: " + e.getMessage());
                            }
                        });
                    } catch (Exception e) {
                        Log.e(TAG, "process cmd item: " + e.getMessage());
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "pollCommands: " + e.getMessage());
            } catch (Throwable t) {
                Log.e(TAG, "pollCommands FATAL: " + t.getMessage());
            }
        });
    }

    // ---- AlarmManager restart ----

    private void scheduleAlarmRestart() {
        try {
            Intent intent = new Intent(this, RelayBridgeService.class);
            PendingIntent pi = PendingIntent.getService(this, ALARM_REQ, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            am.setRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + ALARM_INTERVAL, ALARM_INTERVAL, pi);
        } catch (Exception e) {
            Log.e(TAG, "Alarm eroare: " + e.getMessage());
        }
    }

    // ---- Command execution ----

    private JSONObject executeCommand(String cmd, JSONObject params) {
        JSONObject result = new JSONObject();
        try {
            switch (cmd) {
                case "play_url": cmdPlayUrl(params.optString("url", ""), result); break;
                case "stop_audio": cmdStopAudio(result); break;
                case "play_tts": cmdPlayTts(params.optString("text", ""), params.optString("lang", "ro"), result); break;
                case "open_url": cmdOpenUrl(params.optString("url", ""), result); break;
                case "open_app": cmdOpenApp(params.optString("package", ""), result); break;
                case "volume": cmdVolume(params.optString("direction", ""), params.optInt("value", -1), result); break;
                case "phone_call": cmdPhoneCall(params.optString("number", ""), result); break;
                case "get_info": result = buildInfo(); result.put("ok", true); break;
                case "open_settings": cmdOpenSettings(params.optString("page", "main"), result); break;
                case "list_apps": cmdListApps(result); break;
                case "media_control": cmdMediaControl(params.optString("action", ""), result); break;
                case "ping": result.put("ok", true); result.put("pong", nowISO()); break;
                default: result.put("ok", false); result.put("error", "Comanda necunoscuta: " + cmd);
            }
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
        return result;
    }

    private void cmdPlayUrl(String url, JSONObject result) {
        try {
            if (url.isEmpty()) { result.put("ok", false); result.put("error", "URL lipsa"); return; }
            cmdStopAudio(new JSONObject());
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mediaPlayer.setDataSource(url);
            mediaPlayer.setOnPreparedListener(mp -> { mp.start(); audioPlaying = true; currentAudioUrl = url; });
            mediaPlayer.setOnCompletionListener(mp -> { audioPlaying = false; currentAudioUrl = ""; });
            mediaPlayer.setOnErrorListener((mp, what, extra) -> { audioPlaying = false; currentAudioUrl = ""; return true; });
            mediaPlayer.prepareAsync();
            result.put("ok", true);
            result.put("event", "audio_preparing");
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdStopAudio(JSONObject result) {
        if (mediaPlayer != null) {
            try { if (mediaPlayer.isPlaying()) mediaPlayer.stop(); mediaPlayer.release(); } catch (Exception e) {}
            mediaPlayer = null;
        }
        audioPlaying = false;
        currentAudioUrl = "";
        try { result.put("ok", true); } catch (Exception e) {}
    }

    private void cmdPlayTts(String text, String lang, JSONObject result) {
        try {
            if (text.isEmpty()) { result.put("ok", false); result.put("error", "Text lipsa"); return; }
            if (!ttsReady) { result.put("ok", false); result.put("error", "TTS nu e gata"); return; }
            Locale loc = new Locale(lang);
            int langResult = tts.setLanguage(loc);
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                Locale locAlt = new Locale(lang, lang.toUpperCase());
                int altResult = tts.setLanguage(locAlt);
                if (altResult == TextToSpeech.LANG_MISSING_DATA || altResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                    result.put("ok", false);
                    result.put("error", "Limba '" + lang + "' nu e instalata. Instaleaza din Setari > Limba > Text-to-Speech.");
                    return;
                }
            }
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "relay_tts");
            result.put("ok", true);
            result.put("lang", tts.getLanguage() != null ? tts.getLanguage().toString() : lang);
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdOpenUrl(String url, JSONObject result) {
        try {
            if (url.isEmpty()) { result.put("ok", false); result.put("error", "URL lipsa"); return; }
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            result.put("ok", true);
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdOpenApp(String packageName, JSONObject result) {
        try {
            if (packageName.isEmpty()) { result.put("ok", false); result.put("error", "Package lipsa"); return; }
            Intent i = getPackageManager().getLaunchIntentForPackage(packageName);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                result.put("ok", true);
            } else {
                result.put("ok", false);
                result.put("error", "Aplicatia nu exista: " + packageName);
            }
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdVolume(String direction, int value, JSONObject result) {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            switch (direction) {
                case "up": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); break;
                case "down": am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); break;
                case "set":
                    if (value >= 0 && value <= 100) {
                        int vol = (int) Math.round(value * max / 100.0);
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, AudioManager.FLAG_SHOW_UI);
                    }
                    break;
            }
            result.put("ok", true);
            result.put("volume", getVolumePercent());
            result.put("volume_steps", max);
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdPhoneCall(String number, JSONObject result) {
        try {
            if (number.isEmpty()) { result.put("ok", false); result.put("error", "Numar lipsa"); return; }
            Intent i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + number));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            result.put("ok", true);
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdOpenSettings(String page, JSONObject result) {
        try {
            String action;
            switch (page) {
                case "accessibility": action = Settings.ACTION_ACCESSIBILITY_SETTINGS; break;
                case "wifi": action = Settings.ACTION_WIFI_SETTINGS; break;
                case "bluetooth": action = Settings.ACTION_BLUETOOTH_SETTINGS; break;
                case "battery": action = Settings.ACTION_BATTERY_SAVER_SETTINGS; break;
                default: action = Settings.ACTION_SETTINGS; break;
            }
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            result.put("ok", true);
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdListApps(JSONObject result) {
        try {
            PackageManager pm = getPackageManager();
            Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
            mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(mainIntent, 0);
            JSONArray list = new JSONArray();
            for (ResolveInfo ri : apps) {
                JSONObject app = new JSONObject();
                app.put("package", ri.activityInfo.packageName);
                app.put("label", ri.loadLabel(pm).toString());
                list.put(app);
            }
            result.put("ok", true);
            result.put("apps", list);
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    private void cmdMediaControl(String action, JSONObject result) {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            int keyCode;
            switch (action) {
                case "play": keyCode = KeyEvent.KEYCODE_MEDIA_PLAY; break;
                case "pause": keyCode = KeyEvent.KEYCODE_MEDIA_PAUSE; break;
                case "next": keyCode = KeyEvent.KEYCODE_MEDIA_NEXT; break;
                case "prev": keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS; break;
                default: keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE; break;
            }
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
            result.put("ok", true);
        } catch (Exception e) {
            try { result.put("ok", false); result.put("error", e.getMessage()); } catch (Exception e2) {}
        }
    }

    // ---- Helpers ----

    private String getWifiName() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    android.net.ConnectivityManager cm =
                        (android.net.ConnectivityManager) getApplicationContext().getSystemService(CONNECTIVITY_SERVICE);
                    android.net.Network net = cm.getActiveNetwork();
                    if (net != null) {
                        android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                        if (nc != null) {
                            Object ti = nc.getTransportInfo();
                            if (ti instanceof WifiInfo) {
                                String ssid = ((WifiInfo) ti).getSSID();
                                if (ssid != null && !ssid.equals("<unknown ssid>")) {
                                    return ssid.replace("\"", "");
                                }
                            }
                        }
                    }
                } catch (Exception e) {}
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null) {
                    String ssid = wi.getSSID();
                    if (ssid != null && !ssid.equals("<unknown ssid>")) {
                        return ssid.replace("\"", "");
                    }
                }
            }
        } catch (Exception e) {}
        return "";
    }

    private int getVolumePercent() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            int vol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            return max > 0 ? (int) Math.round(vol * 100.0 / max) : 0;
        } catch (Exception e) { return 0; }
    }

    // ---- Notification ----

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH, "Relay", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CH)
            : new Notification.Builder(this);
        return b.setContentTitle("ACM Remote")
            .setContentText("Protectie activa")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build();
    }
}
