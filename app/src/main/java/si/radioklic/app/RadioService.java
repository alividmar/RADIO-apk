package si.radioklic.app;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.audiofx.LoudnessEnhancer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Metadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.extractor.metadata.icy.IcyInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Predvajanje, naslovi skladb, dvig glasnosti ob govoru, časovnik in gumbi na zaklenjenem zaslonu.
 * Vse teče tukaj (ne v spletni strani), zato deluje tudi pri ugasnjenem zaslonu.
 */
public class RadioService extends Service {

    static final String PLAY = "si.radioklic.PLAY", STOP = "si.radioklic.STOP", NEXT = "si.radioklic.NEXT",
            PREV = "si.radioklic.PREV", CLOSE = "si.radioklic.CLOSE", RESUME = "si.radioklic.RESUME";
    private static final String CHANNEL = "predvajanje";
    private static final int NOTIF = 1;
    private static final int[] DELAYS = {1, 2, 4, 8, 15, 30};
    private static final int MAX_RETRY = 12;

    /** Prejemnik stanja: odprta aplikacija. */
    interface Listener { void onState(JSONObject s); }
    static Listener listener;
    static RadioService self;

    private final Handler h = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private AudioManager audio;
    private MediaSession session;
    private ExoPlayer player;
    private LoudnessEnhancer enhancer;
    private Bitmap art;
    private PowerManager.WakeLock budi;

    private String state = "stopped", msg = "", name = "", url = "", kw = "", title = "";
    private int idx = -1, retry = 0;
    private boolean test = false, everPlayed = false;
    private long timerEnd = 0, titleSince = 0;
    private boolean timerFade = true;

    // dvig glasnosti: base = glasnost, ki jo je izbral uporabnik (stopnja sistema)
    private boolean boosting = false;
    private int base = -1, lastSet = -1, target = -1;

    // ───────────── Zagon in ukazi ─────────────

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("radio", MODE_PRIVATE); }

    /** Besedilo v jeziku, ki je izbran v aplikaciji. */
    static String t(Context c, String sl, String en) { return prefs(c).getBoolean("en", false) ? en : sl; }

    /** Pokliče odprta aplikacija ali gumb v obvestilu. */
    static void send(Context c, String action, String json) {
        Intent i = new Intent(c, RadioService.class).setAction(action);
        if (json != null) i.putExtra("json", json);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    // Med pavzo sme Android storitev in predvajalnik na zaklenjenem zaslonu po nekaj minutah odstraniti.
    // Zato ju takrat zamenja navadno obvestilo z istimi gumbi.
    private boolean zaprto;

    private static PendingIntent budilka(Context c) {
        return PendingIntent.getBroadcast(c, 7, new Intent(c, Nadaljuj.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    private void caka(boolean da) {
        AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
        am.cancel(budilka(this));
        if (da) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 5 * 60_000L, budilka(this));
    }

    @SuppressWarnings("deprecation")
    static void mirno(Context c) {
        RadioService r = self;
        if (r != null && (r.active() || r.zaprto)) return;
        String ime;
        Bitmap slika;
        try {
            JSONObject o = new JSONObject(prefs(c).getString("zadnja", ""));
            ime = o.optString("name", "RadioKlic");
            slika = decode(o.optString("icon"));
        } catch (JSONException e) { return; }
        if (r != null) r.session.setActive(false);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL).setTimeoutAfter(12 * 3600_000L) : new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_obvestilo).setContentTitle(ime).setContentText(t(c, "Ustavljeno", "Stopped")).setLargeIcon(slika)
                .setContentIntent(PendingIntent.getActivity(c, 9, new Intent(c, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setVisibility(Notification.VISIBILITY_PUBLIC).setShowWhen(false)
                .addAction(android.R.drawable.ic_media_previous, t(c, "Prejšnja", "Previous"), action(c, PREV, 1))
                .addAction(android.R.drawable.ic_media_play, t(c, "Predvajaj", "Play"), action(c, RESUME, 3))
                .addAction(android.R.drawable.ic_media_next, t(c, "Naslednja", "Next"), action(c, NEXT, 4));
        ((NotificationManager) c.getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF, b.build());
    }

    /** Seznam postaj z ikonami je prevelik za nastavitve, zato je v svoji datoteki. */
    static void shrani(Context c, String json) {
        try (FileOutputStream o = c.openFileOutput("postaje.json", MODE_PRIVATE)) { o.write(json.getBytes(StandardCharsets.UTF_8)); }
        catch (IOException ignored) { }
    }
    private static String preberi(Context c) {
        try (FileInputStream in = c.openFileInput("postaje.json")) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) { return "[]"; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        self = this;
        prefs = prefs(this);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Predvajanje", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
        budi = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "radioklic:povezava");
        budi.setReferenceCounted(false);
        session = new MediaSession(this, "RadioKlic");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume(); }
            @Override public void onPause() { stopRadio(); }
            @Override public void onStop() { stopRadio(); }
            @Override public void onSkipToNext() { skip(1); }
            @Override public void onSkipToPrevious() { skip(-1); }
        }, h);
        // Če je bila aplikacija prekinjena med dvigom, povrni prejšnjo glasnost
        int old = prefs.getInt("povrni", -1);
        if (old >= 0) { setSystem(old); prefs.edit().remove("povrni").apply(); }
        lastSet = level();
        getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver);
        h.postDelayed(tick, 1000);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        String a = i == null ? CLOSE : String.valueOf(i.getAction());
        if (CLOSE.equals(a)) { close(); return START_NOT_STICKY; }
        foreground();   // Android zahteva obvestilo takoj po zagonu
        switch (a) {
            case PLAY:
                try { play(new JSONObject(i.getStringExtra("json"))); } catch (JSONException | NullPointerException e) { stopRadio(); }
                break;
            case RESUME: resume(); break;
            case NEXT: skip(1); break;
            case PREV: skip(-1); break;
            default: stopRadio();
        }
        return START_NOT_STICKY;
    }

    private void play(JSONObject o) {
        idx = o.optInt("idx", -1);
        name = o.optString("name", "RadioKlic");
        url = o.optString("url");
        kw = o.optString("kw");
        test = o.optBoolean("test");
        String icon = o.optString("icon");
        art = decode(icon);
        if (!test) prefs.edit().putString("zadnja", o.toString()).apply();
        retry = 0;
        everPlayed = false;
        open();
    }

    /** Predvajaj zadnjo postajo (gumb v obvestilu, slušalke). */
    private void resume() {
        String last = prefs.getString("zadnja", null);
        if (last == null) { stopRadio(); return; }
        try { play(new JSONObject(last)); } catch (JSONException e) { stopRadio(); }
    }

    private void skip(int d) {
        try {
            JSONArray a = new JSONArray(preberi(this));
            if (a.length() == 0) { resume(); return; }
            int cur = idx;
            if (cur < 0) cur = new JSONObject(prefs.getString("zadnja", "{}")).optInt("idx", 0);
            // Samo postaje, ki so na zaslonu (9, 18 ali 0 = vse)
            int lim = prefs.getInt("naZaslonu", 9), len = lim > 0 ? Math.min(lim, a.length()) : a.length();
            int n = cur >= len ? (d > 0 ? 0 : len - 1) : ((cur + d) % len + len) % len;
            JSONObject o = a.getJSONObject(n);
            o.put("idx", n);
            play(o);
        } catch (JSONException e) { stopRadio(); }
    }

    // ───────────── Predvajalnik ─────────────

    private void open() {
        h.removeCallbacks(reopen);
        endBoost();
        title = "";
        titleSince = SystemClock.elapsedRealtime();
        if (player == null) player = create();
        state = "loading";
        msg = "";
        player.setVolume(1f);
        player.setMediaItem(MediaItem.fromUri(url));
        player.prepare();
        player.setPlayWhenReady(true);
        foreground();
        emit();
    }

    private final Runnable reopen = this::open;

    private ExoPlayer create() {
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent("Mozilla/5.0 RadioKlic")
                .setConnectTimeoutMs(10000).setReadTimeoutMs(15000)
                .setAllowCrossProtocolRedirects(true);
        ExoPlayer p = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(http))
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                .setHandleAudioBecomingNoisy(true)      // odklop slušalk ustavi radio
                .setWakeMode(C.WAKE_MODE_NETWORK)       // igra tudi pri ugasnjenem zaslonu
                .build();
        p.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_READY) {
                    retry = 0; everPlayed = true; state = "playing"; msg = "";
                    checkBoost();       // naslov lahko pride, še preden zvok steče
                } else if (s == Player.STATE_BUFFERING) {
                    state = "loading";
                } else if (s == Player.STATE_ENDED) {
                    again("Tok se je končal"); return;
                } else return;
                foreground();
                emit();
            }
            @Override public void onPlayerError(PlaybackException e) { again(e.getErrorCodeName()); }
            @Override public void onPlayWhenReadyChanged(boolean on, int reason) {
                // druga aplikacija je prevzela zvok ali pa so se odklopile slušalke
                if (!on && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) stopRadio();
            }
            @Override public void onMetadata(Metadata m) {
                for (int i = 0; i < m.length(); i++)
                    if (m.get(i) instanceof IcyInfo) onTitle(Naslov.preberi(((IcyInfo) m.get(i)).rawMetadata));
            }
        });
        return p;
    }

    private void again(String why) {
        // Tok, ki je že igral, poskušaj obnoviti dlje; nov naslov samo dvakrat
        if (retry >= (everPlayed ? MAX_RETRY : 1)) {
            msg = why;
            halt("failed");
            return;
        }
        endBoost();
        state = "retry";
        msg = why;
        int d = DELAYS[Math.min(retry++, DELAYS.length - 1)];
        h.removeCallbacks(reopen);
        h.postDelayed(reopen, d * 1000L);
        budi.acquire(d * 1000L + 5000);     // med čakanjem predvajalnik telefona ne drži budnega
        foreground();
        emit();
    }

    void stopRadio() { msg = ""; halt("stopped"); }

    private void halt(String s) {
        h.removeCallbacks(reopen);
        endBoost();
        state = s;
        title = "";
        timerEnd = 0;
        if (enhancer != null) { try { enhancer.release(); } catch (RuntimeException ignored) { } enhancer = null; }
        ExoPlayer p = player;
        player = null;
        if (p != null) p.release();
        // Obvestilo z gumbom Predvajaj ostane, dokler ga uporabnik ne odstrani
        foreground();
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_DETACH);
        caka(true);
        emit();
    }

    private void close() {
        if (player != null) halt("stopped");
        zaprto = true;
        caka(false);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(NOTIF);
        stopSelf();
    }

    @Override public void onTaskRemoved(Intent i) { if (player == null && !"retry".equals(state)) close(); }

    @Override
    public void onDestroy() {
        endBoost();
        h.removeCallbacksAndMessages(null);
        getContentResolver().unregisterContentObserver(volumeObserver);
        if (player != null) { player.release(); player = null; }
        session.release();
        if (budi.isHeld()) budi.release();
        boolean ustavljen = !zaprto && !active();
        self = null;
        if (ustavljen) mirno(this);     // sistem je zaprl storitev med pavzo
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    // ───────────── Naslov skladbe in dvig ob govoru ─────────────

    private void onTitle(String t) {
        if (t == null || t.equals(title)) return;
        title = t;
        titleSince = SystemClock.elapsedRealtime();
        checkBoost();
        foreground();
        emit();
    }

    /** Ali naslov vsebuje katero od besed za govor? */
    void checkBoost() {
        boolean on = false;
        if ("playing".equals(state) && !title.isEmpty() && prefs.getBoolean("dvig", false)) {
            long stale = prefs.getInt("staro", 90) * 60000L;
            boolean stuck = stale > 0 && SystemClock.elapsedRealtime() - titleSince > stale;
            on = !stuck && Naslov.vsebuje(title, kw.isEmpty() ? prefs.getString("besede", "") : kw);
        }
        if (on && !boosting) startBoost();
        else if (!on && boosting) rampDown();
        else if (on) startBoost();      // velikost dviga se je morda spremenila
    }

    private int max() { return Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)); }
    private int level() { return audio.getStreamVolume(AudioManager.STREAM_MUSIC); }

    private void setSystem(int v) {
        v = Math.max(0, Math.min(max(), v));
        lastSet = v;
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); }
        catch (SecurityException ignored) { lastSet = level(); }    // način Ne moti
    }

    private void startBoost() {
        if (!boosting) { base = level(); boosting = true; prefs.edit().putInt("povrni", base).apply(); }
        if (base == 0) { target = 0; return; }       // utišano ostane utišano
        double want = base / (double) max() + prefs.getInt("dvigPct", 30) / 100.0;
        target = Math.max(base + (want > base / (double) max() ? 1 : 0), (int) Math.round(Math.min(1, want) * max()));
        target = Math.min(max(), target);
        loud(want > 1 ? want : 1);
        ramp();
    }

    /** Ojačanje nad najvišjo glasnost telefona. */
    private void loud(double gain) {
        try {
            if (enhancer == null) {
                if (gain <= 1 || player == null || player.getAudioSessionId() == C.AUDIO_SESSION_ID_UNSET) return;
                enhancer = new LoudnessEnhancer(player.getAudioSessionId());
            }
            enhancer.setTargetGain((int) Math.round(2000 * Math.log10(gain)));
            enhancer.setEnabled(gain > 1);
        } catch (RuntimeException ignored) { enhancer = null; }     // naprava tega ne podpira
    }

    private void rampDown() {
        target = base;
        boosting = false;
        loud(1);
        prefs.edit().remove("povrni").apply();
        ramp();
    }

    /** Postopno proti ciljni glasnosti, v približno dveh sekundah. */
    private void ramp() {
        h.removeCallbacks(step);
        stepMs = Math.max(60, 2000 / Math.max(1, Math.abs(target - level())));
        h.post(step);
    }
    private int stepMs = 150;
    private final Runnable step = new Runnable() {
        @Override public void run() {
            int cur = level();
            if (cur != target) {
                setSystem(cur + (target > cur ? 1 : -1));
                if (level() != cur) h.postDelayed(this, stepMs);
            }
            emit();
        }
    };

    /** Takojšnja povrnitev (ustavitev, menjava postaje). */
    private void endBoost() {
        h.removeCallbacks(step);
        if (target >= 0 && base >= 0 && level() != base && (boosting || target == base)) setSystem(base);
        if (boosting) prefs.edit().remove("povrni").apply();
        boosting = false;
        target = -1;
        loud(1);
    }

    private final ContentObserver volumeObserver = new ContentObserver(h) {
        @Override public void onChange(boolean own) {
            int cur = level();
            if (cur == lastSet) return;
            // Uporabnik je pritisnil tipko za glasnost: njegova izbira velja
            int d = cur - lastSet;
            lastSet = cur;
            h.removeCallbacks(step);
            if (boosting) {
                base = cur == 0 ? 0 : Math.max(1, Math.min(max(), base + d));
                target = cur;
                prefs.edit().putInt("povrni", base).apply();
            } else target = -1;
            emit();
        }
    };

    /** Drsnik v aplikaciji. */
    void setVolume(double v) {
        int n = (int) Math.round(Math.max(0, Math.min(1, v)) * max());
        if (boosting) { base = n; prefs.edit().putInt("povrni", n).apply(); if (n == 0) { target = 0; setSystem(0); emit(); } else startBoost(); }
        else { h.removeCallbacks(step); target = -1; setSystem(n); emit(); }
    }

    // ───────────── Časovnik ─────────────

    void setTimer(int min, boolean fade) {
        timerEnd = min > 0 ? System.currentTimeMillis() + min * 60000L : 0;
        timerFade = fade;
        if (player != null) player.setVolume(1f);
        emit();
    }

    private int ticks = 0;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            h.postDelayed(this, 1000);
            if (timerEnd > 0) {
                long left = timerEnd - System.currentTimeMillis();
                if (left <= 0) { stopRadio(); return; }
                if (timerFade && left < 60000 && player != null) player.setVolume(left / 60000f);
            }
            if (++ticks % 30 == 0 && boosting) checkBoost();   // naslov, ki se predolgo ne spremeni
        }
    };

    // ───────────── Stanje, obvestilo ─────────────

    static JSONObject idle(Context c) {
        AudioManager a = (AudioManager) c.getSystemService(AUDIO_SERVICE);
        JSONObject o = new JSONObject();
        try {
            double v = a.getStreamVolume(AudioManager.STREAM_MUSIC) / (double) Math.max(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            o.put("st", "stopped").put("idx", -1).put("vol", v).put("cur", v).put("timer", 0);
        } catch (JSONException ignored) { }
        return o;
    }

    void emit() {
        if (listener == null) return;
        JSONObject o = new JSONObject();
        try {
            double cur = level() / (double) max();
            o.put("st", state).put("idx", idx).put("name", name).put("title", title).put("msg", msg)
             .put("test", test).put("boost", boosting).put("cur", cur)
             .put("vol", boosting ? base / (double) max() : cur).put("timer", timerEnd);
        } catch (JSONException ignored) { }
        listener.onState(o);
    }

    private static Bitmap decode(String icon) {
        int k = icon.indexOf("base64,");
        if (!icon.startsWith("data:image/") || k < 0) return null;
        try {
            byte[] b = Base64.decode(icon.substring(k + 7), Base64.DEFAULT);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(b, 0, b.length, o);
            o.inSampleSize = Math.max(1, Math.max(o.outWidth, o.outHeight) / 400);
            o.inJustDecodeBounds = false;
            return BitmapFactory.decodeByteArray(b, 0, b.length, o);
        } catch (IllegalArgumentException e) { return null; }
    }

    private boolean active() { return "playing".equals(state) || "loading".equals(state) || "retry".equals(state); }

    private PendingIntent action(String a, int code) { return action(this, a, code); }

    private static PendingIntent action(Context c, String a, int code) {
        Intent i = new Intent(c, RadioService.class).setAction(a);
        int f = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return Build.VERSION.SDK_INT >= 26 && !CLOSE.equals(a)
                ? PendingIntent.getForegroundService(c, code, i, f) : PendingIntent.getService(c, code, i, f);
    }

    @SuppressWarnings("deprecation")
    private void foreground() {
        boolean on = active();
        if (on) { zaprto = false; caka(false); }
        String line = "retry".equals(state) ? t(this, "Ponovno povezujem…", "Reconnecting…") : "loading".equals(state) ? t(this, "Povezujem…", "Connecting…")
                : "failed".equals(state) ? t(this, "Postaja ne igra", "Station is not playing") : title;
        MediaMetadata.Builder md = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, line.isEmpty() ? name : line)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, line.isEmpty() ? "RadioKlic" : name);
        if (art != null) md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);
        session.setMetadata(md.build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_STOP | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState("playing".equals(state) ? PlaybackState.STATE_PLAYING : on ? PlaybackState.STATE_BUFFERING
                        : PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build());
        session.setActive(true);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Notification n = b.setSmallIcon(R.drawable.ic_obvestilo)
                .setContentTitle(name.isEmpty() ? "RadioKlic" : name)
                .setContentText(line)
                .setLargeIcon(art)
                .setContentIntent(PendingIntent.getActivity(this, 9, new Intent(this, MainActivity.class),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setDeleteIntent(action(CLOSE, 5))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(on)
                .setShowWhen(false)
                .addAction(android.R.drawable.ic_media_previous, t(this, "Prejšnja", "Previous"), action(PREV, 1))
                .addAction(on ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        on ? t(this, "Ustavi", "Stop") : t(this, "Predvajaj", "Play"), on ? action(STOP, 2) : action(RESUME, 3))
                .addAction(android.R.drawable.ic_media_next, t(this, "Naslednja", "Next"), action(NEXT, 4))
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2))
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIF, n);
        } catch (IllegalStateException e) {
            // Android 12+: zagon iz ozadja ni dovoljen; pokaži samo obvestilo
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIF, n);
        }
    }
}
