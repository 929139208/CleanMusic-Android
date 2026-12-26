package com.example.musicplayer;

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
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 后台播放服务：本地/在线播放、队列、模式、续播、睡眠定时 */
public class PlaybackService extends Service {
    private static final String TAG = "PlaybackService";
    private static final String CHANNEL = "music_playback";
    private static final String PREF = "music_prefs";
    private static final String K_ORDER = "order_mode";
    private static final String K_RECENT = "recent_songs";
    private static final String K_LAST_SONG = "last_song";
    private static final String K_LAST_POS = "last_pos";
    // 音效设置持久化 key
    private static final String K_EQ_ON = "eq_on";
    private static final String K_EQ_BANDS = "eq_bands";       // 10 段增益(毫贝)
    private static final String K_LOUD_ON = "loud_on";
    private static final String K_LOUD_GAIN = "loud_gain";     // 响度目标(毫贝)
    private static final String K_VINYL_ON = "vinyl_on";       // 黑胶封面开关

    public static final String ACTION_NEXT = "com.example.musicplayer.NEXT";
    public static final String ACTION_PREV = "com.example.musicplayer.PREV";
    public static final String ACTION_TOGGLE = "com.example.musicplayer.TOGGLE";
    public static final String ACTION_FAVORITE = "com.example.musicplayer.FAVORITE";

    public static final int ORDER_ALL = 0;       // 顺序播放（播完列表停止）
    public static final int ORDER_SINGLE = 1;    // 单曲循环
    public static final int ORDER_SHUFFLE = 2;   // 随机播放
    public static final int ORDER_LOOP = 3;      // 列表循环（播完回到开头）

    private MediaPlayer player;
    private Equalizer equalizer;
    private LoudnessEnhancer loudnessEnhancer;
    private int audioSessionId = -1;
    private final List<Song> playlist = new ArrayList<>();
    // 本地音乐索引： ONLY 用于给在线歌匹配本地高音质文件，不参与播放队列
    private final List<Song> localIndex = new ArrayList<>();
    private int current = -1;
    private int orderMode = ORDER_ALL;
    private int pendingSeek = 0;
    private int playToken = 0;
    private boolean prepared = false;
    private boolean pausedByUser = true;
    private final Set<String> cacheRetryKeys = new HashSet<>();
    // 在线歌直链播放失败时，强制切备用音源重试（每首歌只切一次，避免死循环）
    private final Set<String> sourceRetryKeys = new HashSet<>();
    // 试听片段兜底：播放器实测时长远小于歌曲标称时长时强切完整源（每首歌只切一次）
    private final Set<String> previewGuardKeys = new HashSet<>();
    // 正在联网解析当前歌的直链：界面据此显示「正在获取在线播放地址…」而不是停在上一首
    private volatile boolean resolving = false;
    private MediaSessionCompat mediaSession;
    private SharedPreferences prefs;
    private final Random random = new Random();

    // ===== 诚实音质 / 弱网缓冲 / 蓝牙路由 =====
    private AudioSpec currentSpec;                 // 当前实播解码规格（未测出为 null）
    private final ExecutorService probeExecutor = Executors.newCachedThreadPool();
    private Future<?> probeTask;
    private long bufferingSinceMs = 0;             // 缓冲开始时间，0=未缓冲
    private long lastPosCheck = -1;                // 上一次卡顿检测时的播放进度
    private int stallCount = 0;                    // 连续无进展次数
    private final Set<String> stallRecoveredKeys = new HashSet<>(); // 每首歌最多自愈一次
    private AudioManager audioManager;
    private AudioDeviceCallback audioDeviceCallback;
    private long btAddedAtMs = 0;                  // 蓝牙 A2DP 接入时间（用于防抖）
    private long btRemovedAtMs = 0;                // 蓝牙 A2DP 断开时间（用于 2.2s 滞回）

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable saveRunnable = new Runnable() {
        @Override public void run() {
            saveState();
            checkStall();
            mainHandler.postDelayed(this, 3000);
        }
    };
    private final Runnable sleepRunnable = () -> {
        pause();
        status("睡眠定时已到，已暂停");
    };

    public interface ProgressListener {
        void onProgress(int pos, int dur);
        void onStateChanged(boolean playing, int index);
        void onCompletion();
        void onStatus(String text);
        default void onFavoritesChanged() {}   // 通知栏红心改动后让界面刷新喜爱列表
        default void onAudioSpec(AudioSpec spec) {} // 实播解码规格探测结果
    }
    private ProgressListener listener;

    public class Bind extends Binder {
        public PlaybackService getService() { return PlaybackService.this; }
    }
    private final Bind binder = new Bind();

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public void onCreate() {
        super.onCreate();
        MusicApi.init(this);
        prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        orderMode = prefs.getInt(K_ORDER, ORDER_ALL);
        createChannel();

        player = new MediaPlayer();
        player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        audioSessionId = player.getAudioSessionId();
        initAudioFx();
        player.setOnCompletionListener(mp -> {
            if (orderMode == ORDER_SINGLE) {
                // 单曲循环：重播当前
                try { mp.seekTo(0); mp.start(); } catch (Throwable ignored) {}
            } else if (orderMode == ORDER_ALL && current >= 0 && current == playlist.size() - 1) {
                // 顺序播放：最后一首播完就停止
                pausedByUser = true;
                notifyState();
                updateNotification();
            } else {
                // 列表循环 / 随机播放
                nextAuto();
            }
        });
        player.setOnPreparedListener(mp -> {
            // 试听片段兜底：列表标称几分钟、实际只给 30 秒片段的，用播放器实测时长的把它拦下，
            // 自动改走主站完整源（每首歌只强切一次，避免死循环）。
            Song cur = currentSong();
            if (cur != null && cur.online && !cur.usingLocalCopy
                    && cur.duration >= 60_000L
                    && (cur.cachePath == null || cur.cachePath.isEmpty())) {
                int actual = 0;
                try { actual = mp.getDuration(); } catch (Throwable ignored) {}
                if (actual > 0 && actual < cur.duration * 6 / 10
                        && !previewGuardKeys.contains(cur.cacheKey())) {
                    previewGuardKeys.add(cur.cacheKey());
                    prepared = false;
                    AudioCache.remove(this, cur);
                    cur.cachePath = null;
                    cur.streamUrl = null;
                    MusicApi.invalidateUrl(cur);
                    resolving = true;
                    status("检测到试听片段，正在切换完整音源…");
                    final int token = playToken;
                    MusicApi.resolveFullVersion(cur, (url, err) -> {
                        if (token != playToken) return;
                        resolving = false;
                        if (url == null) {
                            status("该歌曲目前只有试听，暂无完整版音源");
                            notifyState();
                            return;
                        }
                        cur.streamUrl = url;
                        lastRoute = "完整音源";
                        startSource(cur);
                    });
                    return;
                }
            }
            prepared = true;
            if (pendingSeek > 0) {
                try { mp.seekTo(pendingSeek); } catch (Throwable ignored) {}
                pendingSeek = 0;
            }
            try { mp.start(); } catch (Throwable ignored) {}
            saveState();
            notifyState();
            updateNotification();
            schedulePrefetchNext();
        });
        player.setOnErrorListener((mp, what, extra) -> {
            Log.e(TAG, "player error what=" + what + " extra=" + extra);
            Song s = currentSong();
            // ① 本地缓存文件损坏：删掉缓存并回退到在线直链（每首歌只回退一次）
            if (s != null && s.online && s.cachePath != null && !s.cachePath.isEmpty()
                    && !s.usingLocalCopy && !cacheRetryKeys.contains(s.cacheKey())) {
                cacheRetryKeys.add(s.cacheKey());
                AudioCache.remove(this, s);
                s.cachePath = null;
                status("缓存不可用，改用在线播放");
                startSong(s);
                return true;
            }
            // ② 在线直链失效（过期/403）：强制切备用音源重解析再播（每首歌只切一次）
            if (s != null && s.online && !s.usingLocalCopy
                    && !sourceRetryKeys.contains(s.cacheKey())) {
                sourceRetryKeys.add(s.cacheKey());
                final int token = ++playToken;
                final Song target = s;
                MusicApi.invalidateUrl(s);
                s.streamUrl = null;
                status("播放地址失效，切换备用音源…");
                MusicApi.resolveUrlFromBackup(s, (url, err) -> {
                    if (token != playToken) return;
                    if (url == null) {
                        status("备用音源也失效，试试下一首");
                        return;
                    }
                    target.streamUrl = url;
                    startSource(target);
                });
                return true;
            }
            if (prepared) status("播放出错，试试下一首");
            return true;
        });
        // 弱网缓冲滞回防抖：开始 900ms 后才提示，结束 1200ms 后才恢复，避免状态行来回闪
        player.setOnInfoListener((mp, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                bufferingSinceMs = System.currentTimeMillis();
                mainHandler.postDelayed(() -> {
                    if (bufferingSinceMs > 0 && isPlaying()) status("网络缓冲中…");
                }, 900);
            } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                bufferingSinceMs = 0;
                mainHandler.postDelayed(() -> {
                    if (bufferingSinceMs == 0) {
                        lastPosCheck = -1;
                        stallCount = 0;
                        notifyState();   // 恢复显示真实规格状态行
                    }
                }, 1200);
            }
            return true;
        });

        mediaSession = new MediaSessionCompat(this, "MusicPlayer");
        mediaSession.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onStop() { pause(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
            @Override public void onCustomAction(String action, Bundle extras) {
                if ("ACTION_FAVORITE".equals(action)) toggleFavoriteFromNotification();
            }
        });
        // 关键：激活媒体会话，系统（含 OPPO 下拉快捷播放/蓝牙/耳机）才会认这个播放器
        mediaSession.setActive(true);
        syncMediaSession();

        IntentFilter controls = new IntentFilter();
        controls.addAction(ACTION_NEXT);
        controls.addAction(ACTION_PREV);
        controls.addAction(ACTION_TOGGLE);
        controls.addAction(ACTION_FAVORITE);
        controls.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, controls, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, controls);
        }
        setupAudioDeviceMonitor();
        mainHandler.post(saveRunnable);
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (ACTION_NEXT.equals(a)) next();
            else if (ACTION_PREV.equals(a)) prev();
            else if (ACTION_TOGGLE.equals(a)) toggle();
            else if (ACTION_FAVORITE.equals(a)) toggleFavoriteFromNotification();
            else if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(a)) {
                // 2.2 秒滞回：蓝牙瞬断/重连不误暂停，真断开才暂停避免突然外放
                btRemovedAtMs = System.currentTimeMillis();
                mainHandler.postDelayed(() -> {
                    if (btRemovedAtMs > 0 && btAddedAtMs == 0
                            && System.currentTimeMillis() - btRemovedAtMs >= 2200) {
                        btRemovedAtMs = 0;
                        pause();
                        status("耳机/蓝牙已断开，已暂停");
                    }
                }, 2300);
            }
        }
    };

    /** 通知栏红心：加入/移出"我的喜爱"，与界面共用同一份 SharedPreferences 数据 */
    private void toggleFavoriteFromNotification() {
        Song s = currentSong();
        if (s == null) { status("还没有正在播放的歌曲"); return; }
        String key = s.cacheKey();
        List<Song> favs = new ArrayList<>();
        String raw = prefs.getString("favorites_songs", null);
        if (raw != null && !raw.isEmpty()) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    Song f = Song.fromJson(arr.optString(i));
                    if (f != null) favs.add(f);
                }
            } catch (Throwable ignored) {}
        }
        boolean wasFav = false;
        for (int i = 0; i < favs.size(); i++) {
            if (favs.get(i).cacheKey().equals(key)) { favs.remove(i); wasFav = true; break; }
        }
        if (!wasFav) favs.add(0, s);
        org.json.JSONArray arr = new org.json.JSONArray();
        for (Song f : favs) arr.put(f.toJson().toString());
        prefs.edit().putString("favorites_songs", arr.toString()).apply();
        status(wasFav ? "已从我的喜爱移除" : "已加入我的喜爱 ♥");
        // 若在线歌加入喜爱且未缓存，后台自动缓存（与界面点心行为一致）
        if (!wasFav && s.online && !AudioCache.isCached(this, s)) {
            AudioCache.download(this, s, null);
        }
        updateNotification();   // 刷新红心图标（实心/空心）
        if (listener != null) listener.onFavoritesChanged();
    }

    /** 当前歌是否已在我的喜爱 */
    private boolean isCurrentFavorite() {
        Song s = currentSong();
        if (s == null) return false;
        String key = s.cacheKey();
        String raw = prefs.getString("favorites_songs", null);
        if (raw == null || raw.isEmpty()) return false;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                Song f = Song.fromJson(arr.optString(i));
                if (f != null && f.cacheKey().equals(key)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public void setListener(ProgressListener l) { listener = l; }

    /** 界面改动收藏后调用，同步刷新通知栏红心图标 */
    public void refreshNotification() { updateNotification(); }

    private void status(String s) { if (listener != null) listener.onStatus(s); }

    public void setPlaylist(List<Song> songs) {
        playlist.clear();
        if (songs != null) playlist.addAll(songs);
    }

    /** 从当前播放队列移除指定位置（只动队列，不删本地文件/喜爱/缓存） */
    public void removeFromPlaylist(int idx) {
        if (idx < 0 || idx >= playlist.size()) return;
        playlist.remove(idx);
        if (playlist.isEmpty()) {
            try { player.reset(); } catch (Throwable ignored) {}
            current = -1;
            pausedByUser = true;
            status("队列已清空");
        } else if (idx < current) {
            current--;              // 删的是当前歌之前的：保持正在播的那首不变
        } else if (idx == current) {
            current = Math.min(current, playlist.size() - 1);
            playIndex(current);     // 删的是正在播的：接着播下一首
            return;
        }
        saveState();
        notifyState();
    }

    /** Activity 扫描本地音乐后同步进来，供在线歌匹配本地高音质文件 */
    public void setLocalLibrary(List<Song> songs) {
        localIndex.clear();
        if (songs != null) localIndex.addAll(songs);
        Log.d(TAG, "本地音乐索引已更新: " + localIndex.size() + " 首");
    }

    /**
     * 给在线歌找本地同名高音质文件。歌名+歌手都归一化匹配才算命中，
     * 避免不同歌手的同名歌误匹配。命中返回本地 Song，否则 null。
     */
    private Song findLocalMatch(Song online) {
        if (online == null || localIndex.isEmpty()) return null;
        String wt = normKey(online.title);
        String wa = normArtist(online.artist);
        if (wt.isEmpty() || wa.isEmpty()) return null;
        // 第一轮：歌名+歌手都匹配
        for (Song local : localIndex) {
            if (local.online) continue;
            if (normKey(local.title).equals(wt) && artistMatch(normArtist(local.artist), wa))
                return local;
        }
        // 第二轮：歌名完全匹配且本地歌手名包含在线歌手（处理"G.E.M.邓紫棋" vs "邓紫棋"）
        for (Song local : localIndex) {
            if (local.online) continue;
            if (normKey(local.title).equals(wt)
                    && (normArtist(local.artist).contains(wa) || wa.contains(normArtist(local.artist))))
                return local;
        }
        return null;
    }

    /** 本地路径是否可播：content/file Uri 直接可用，普通路径查文件存在 */
    private static boolean localPathPlayable(String p) {
        if (p == null || p.isEmpty()) return false;
        if (p.startsWith("content://") || p.startsWith("file://")) return true;
        try { return new java.io.File(p).exists(); } catch (Throwable e) { return false; }
    }

    /** 歌名归一化：去括号副标题、去空格标点、小写 */
    private static String normKey(String t) {
        if (t == null) return "";
        String s = t.replaceAll("[（(].*?[)）]", "")
                .replaceAll("[【\\[].*?[】\\]]", "")
                .replaceAll("[\\s·・_\\-—]", "")
                .replaceAll("[^\\u4e00-\\u9fa5a-zA-Z0-9]", "")
                .toLowerCase();
        return s;
    }

    /** 歌手归一化：只留中英文数字、小写 */
    private static String normArtist(String a) {
        if (a == null) return "";
        return a.replaceAll("[\\s·・_\\-—.]", "")
                .replaceAll("[^\\u4e00-\\u9fa5a-zA-Z0-9]", "")
                .toLowerCase();
    }

    /** 歌手匹配：相等，或一方包含另一方（处理团体/前缀写法差异） */
    private static boolean artistMatch(String local, String online) {
        if (local.equals(online)) return true;
        return local.length() >= 2 && online.length() >= 2
                && (local.contains(online) || online.contains(local));
    }

    public List<Song> getPlaylist() { return playlist; }
    public int getCurrentIndex() { return current; }
    public boolean isResolving() { return resolving; }
    public boolean isPlaying() { return player != null && player.isPlaying(); }

    public void playIndex(int idx) {
        if (idx < 0 || idx >= playlist.size()) return;
        current = idx;
        pendingSeek = 0;
        Song s = playlist.get(idx);
        addRecent(s);
        saveState();
        startSong(s);
    }

    /** 当前歌起播 3 秒后在后台预热下一首直链：下一首（含自动播完切歌）基本秒开 */
    private final Runnable prefetchRunnable = () -> prefetchNextUrl();

    private void schedulePrefetchNext() {
        mainHandler.removeCallbacks(prefetchRunnable);
        mainHandler.postDelayed(prefetchRunnable, 3000);
    }

    private void prefetchNextUrl() {
        if (playlist.size() < 2) return;
        int n = (current + 1) % playlist.size();
        Song next = playlist.get(n);
        if (next == null || !next.online || next.usingLocalCopy) return;
        String cached = AudioCache.cachedPath(this, next);
        if (cached != null && new java.io.File(cached).length() >= 1_200_000L) return;
        MusicApi.warmUrl(next);
    }

    /** 单曲手动选音源：只对下一次解析生效，播完自动恢复自动线路 */
    private int pendingRoute = MusicApi.ROUTE_AUTO;
    private String lastRoute = MusicApi.routeName(MusicApi.ROUTE_AUTO);
    public void setPendingRoute(int route) { pendingRoute = route; }
    public String getLastRoute() { return lastRoute; }
    public void replayCurrent() {
        Song s = currentSong();
        if (s != null) startSong(s);
    }

    private void startSong(Song s) {
        final int token = ++playToken;
        final int route = pendingRoute;
        pendingRoute = MusicApi.ROUTE_AUTO;
        // 切歌立即刷新界面：标题/封面先换成新歌、进度归零、显示「正在获取在线播放地址…」，
        // 不能等联网解析完成才更新（否则上一首播完后界面停在旧歌结尾，看起来像“切不了下一首”）
        prepared = false;
        resolving = false;
        // 切歌时先停下旧音频，避免新歌解析期间还在播上一首
        try {
            if (player != null && player.isPlaying()) player.stop();
        } catch (Throwable ignored) {}
        notifyState();
        if (s.online) {
            s.usingLocalCopy = false;   // 先清除，命中本地高音质时再置 true
            if (route == MusicApi.ROUTE_AUTO) {
                // ① 最高优先：本地音乐库里有同名同歌手的高音质文件 → 直接播本地文件
                Song local = findLocalMatch(s);
                if (local != null && local.path != null && !local.path.isEmpty()
                        && localPathPlayable(local.path)) {
                    s.cachePath = local.path;   // 借用 cachePath 作为播放源，UI 仍按在线歌显示封面/歌词
                    s.usingLocalCopy = true;     // 标记当前播的是本地高音质文件，供状态栏显示
                    lastRoute = "本地高音质";
                    status("播放本地高音质版");
                    startSource(s);
                    return;
                }
                // ② 其次：APP 自己缓存的低音质副本（离线可用、免解析直链）；
                // 小于 1.2MB 的历史试听缓存不复用，改走在线完整源
                String cached = AudioCache.cachedPath(this, s);
                if (cached != null && new java.io.File(cached).length() >= 1_200_000L) {
                    s.cachePath = cached;
                    lastRoute = "本地缓存";
                    status("播放本地缓存");
                    startSource(s);
                    return;
                }
            }
            // 无缓存或手动选源：在线歌的播放直链是临时的，每次播放都强制重新解析
            s.streamUrl = null;
            resolving = true;
            status("正在获取在线播放地址…");
            MusicApi.resolveUrlWithRoute(s, route, (url, err) -> {
                if (token != playToken) return;
                resolving = false;
                if (url == null) {
                    status(err == null ? "播放地址失效" : err);
                    notifyState();
                    return;
                }
                lastRoute = MusicApi.routeName(route);
                s.streamUrl = url;
                startSource(s);
            });
        } else {
            lastRoute = "本地文件";
            startSource(s);
        }
    }

    private void startSource(Song s) {
        try {
            resolving = false;
            prepared = false;
            player.reset();
            bufferingSinceMs = 0;
            lastPosCheck = -1;
            stallCount = 0;
            String probePath = null;
            Uri probeUri = null;
            Map<String, String> probeHeaders = null;
            if (s.online && s.cachePath != null && !s.cachePath.isEmpty()
                    && new java.io.File(s.cachePath).exists()) {
                // 本地缓存优先：按文件路径播放，完全离线
                player.setDataSource(s.cachePath);
                probePath = s.cachePath;
            } else if (s.online && s.streamUrl != null && s.streamUrl.startsWith("http")) {
                Map<String, String> headers = new HashMap<>();
                headers.put("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
                headers.put("Referer", "https://www.yinyueku.cn/");
                headers.put("Origin", "https://www.yinyueku.cn");
                try {
                    player.setDataSource(s.streamUrl);
                } catch (Throwable first) {
                    player.reset();
                    player.setDataSource(this, Uri.parse(s.streamUrl), headers);
                }
                probePath = s.streamUrl;
                probeHeaders = headers;
            } else if (s.path != null && (s.path.startsWith("content://") || s.path.startsWith("file://"))) {
                // 外部传入的 Uri（文件管理器点开的文件）
                player.setDataSource(this, Uri.parse(s.path));
                probeUri = Uri.parse(s.path);
            } else if (s.path != null && !s.path.isEmpty()) {
                player.setDataSource(s.path);
                probePath = s.path;
            } else {
                // 在线歌但没有直链也没有本地路径：回退去解析直链再播
                if (s.online) { startSong(s); return; }
                status("歌曲路径无效，无法播放");
                return;
            }
            probeSpecAsync(probePath, probeUri, probeHeaders);
            player.prepareAsync();
            notifyState();
            updateNotification();
        } catch (Throwable e) {
            Log.e(TAG, "setDataSource failed", e);
            status("播放失败：" + e.getMessage());
        }
    }

    /**
     * 后台探测当前音源的真实解码规格（4 秒超时，失败则保持"未实测"，绝不虚标）。
     * 只读文件头/元数据，不下载整首歌，也不阻塞 prepareAsync。
     */
    private void probeSpecAsync(final String path, final Uri uri,
                                final Map<String, String> headers) {
        if (probeTask != null) probeTask.cancel(true);
        currentSpec = null;
        if (listener != null) listener.onAudioSpec(null);
        final int token = playToken;
        probeTask = probeExecutor.submit(() -> {
            AudioSpec spec = AudioSpec.probe(this, path, uri, headers);
            mainHandler.post(() -> {
                if (token != playToken || spec == null) return;
                currentSpec = spec;
                if (listener != null) listener.onAudioSpec(spec);
                notifyState();
            });
        });
        // 超时保护：直链卡住时放弃等待，不影响后续歌曲探测
        probeExecutor.execute(() -> {
            try { Thread.sleep(4500); } catch (InterruptedException ignored) { return; }
            mainHandler.post(() -> {
                if (probeTask != null && !probeTask.isDone()) probeTask.cancel(true);
            });
        });
    }

    public AudioSpec getCurrentSpec() { return currentSpec; }

    // ===== 音效：10 段 EQ + 响度均衡（系统 audiofx，设备不支持时优雅降级） =====
    private void initAudioFx() {
        try {
            if (audioSessionId > 0) {
                equalizer = new Equalizer(0, audioSessionId);
                loudnessEnhancer = new LoudnessEnhancer(audioSessionId);
                applyAudioFx();
            }
        } catch (Throwable e) {
            Log.w(TAG, "设备不支持音效: " + e.getMessage());
            equalizer = null;
            loudnessEnhancer = null;
        }
    }

    /** 从 prefs 读取设置并应用到系统音效引擎 */
    private void applyAudioFx() {
        boolean eqOn = prefs.getBoolean(K_EQ_ON, false);
        boolean loudOn = prefs.getBoolean(K_LOUD_ON, false);
        try {
            if (equalizer != null) {
                String saved = prefs.getString(K_EQ_BANDS, "");
                if (saved != null && !saved.isEmpty()) {
                    String[] parts = saved.split(",");
                    short bands = equalizer.getNumberOfBands();
                    for (int i = 0; i < Math.min(parts.length, bands); i++) {
                        try {
                            short[] range = equalizer.getBandLevelRange();
                            int v = Integer.parseInt(parts[i].trim());
                            equalizer.setBandLevel((short) i,
                                    (short) Math.max(range[0], Math.min(range[1], v)));
                        } catch (Throwable ignored) {}
                    }
                }
                equalizer.setEnabled(eqOn);
            }
            if (loudnessEnhancer != null) {
                loudnessEnhancer.setTargetGain(prefs.getInt(K_LOUD_GAIN, 500));
                loudnessEnhancer.setEnabled(loudOn);
            }
        } catch (Throwable e) {
            Log.w(TAG, "应用音效失败: " + e.getMessage());
        }
    }

    public boolean isFxSupported() { return equalizer != null || loudnessEnhancer != null; }
    public boolean isEqOn() { return prefs.getBoolean(K_EQ_ON, false); }
    public boolean isLoudOn() { return prefs.getBoolean(K_LOUD_ON, false); }
    public int getLoudGain() { return prefs.getInt(K_LOUD_GAIN, 500); }

    public int getEqBandCount() {
        try { return equalizer != null ? equalizer.getNumberOfBands() : 10; }
        catch (Throwable e) { return 10; }
    }
    public int getEqBandFreq(int i) {
        try { return equalizer != null ? equalizer.getBandFreqRange((short) i)[0] : 0; }
        catch (Throwable e) { return 0; }
    }
    public int getEqBandLevel(int i) {
        try { return equalizer != null ? equalizer.getBandLevel((short) i) : 0; }
        catch (Throwable e) { return 0; }
    }
    public int[] getEqLevelRange() {
        try {
            if (equalizer != null) {
                short[] r = equalizer.getBandLevelRange();
                return new int[]{r[0], r[1]};
            }
        } catch (Throwable ignored) {}
        return new int[]{-1500, 1500};
    }

    public void setEqEnabled(boolean on) {
        prefs.edit().putBoolean(K_EQ_ON, on).apply();
        try { if (equalizer != null) equalizer.setEnabled(on); } catch (Throwable ignored) {}
        status(on ? "音效已开启" : "音效已关闭");
    }

    public void setLoudEnabled(boolean on) {
        prefs.edit().putBoolean(K_LOUD_ON, on).apply();
        try { if (loudnessEnhancer != null) loudnessEnhancer.setEnabled(on); } catch (Throwable ignored) {}
        status(on ? "响度均衡已开启" : "响度均衡已关闭");
    }

    public void setLoudGain(int mb) {
        prefs.edit().putInt(K_LOUD_GAIN, mb).apply();
        try { if (loudnessEnhancer != null) loudnessEnhancer.setTargetGain(mb); } catch (Throwable ignored) {}
    }

    /** 设置某一段增益，同时持久化整段配置 */
    public void setEqBand(int i, int levelMb) {
        if (!prefs.getBoolean(K_EQ_ON, false)) setEqEnabled(true);
        try { if (equalizer != null) equalizer.setBandLevel((short) i, (short) levelMb); } catch (Throwable ignored) {}
        StringBuilder sb = new StringBuilder();
        int n = getEqBandCount();
        for (int k = 0; k < n; k++) {
            if (k > 0) sb.append(",");
            sb.append(k == i ? levelMb : getEqBandLevel(k));
        }
        prefs.edit().putString(K_EQ_BANDS, sb.toString()).apply();
    }

    /** 预设：0=关闭 1=流行 2=摇滚 3=古典 4=电子 5=人声 */
    public void applyEqPreset(int preset) {
        int[][] presets = {
                {0,0,0,0,0,0,0,0,0,0},
                {3,2,0,0,1,2,3,2,1,0},
                {4,3,1,-1,-1,1,3,4,4,3},
                {2,1,0,0,0,0,1,2,2,1},
                {4,2,0,-2,1,3,4,3,2,1},
                {1,1,2,3,4,3,2,1,1,0}
        };
        int which = Math.max(0, Math.min(presets.length - 1, preset));
        int[] base = presets[which];
        int n = getEqBandCount();
        int[] range = getEqLevelRange();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            int v = base[i % base.length] * 300;
            v = Math.max(range[0], Math.min(range[1], v));
            try { if (equalizer != null) equalizer.setBandLevel((short) i, (short) v); } catch (Throwable ignored) {}
            if (i > 0) sb.append(",");
            sb.append(v);
        }
        prefs.edit().putString(K_EQ_BANDS, sb.toString()).apply();
        if (which > 0 && !isEqOn()) setEqEnabled(true);
        status(which == 0 ? "音效已重置" : "已应用预设：" + new String[]{"关闭","流行","摇滚","古典","电子","人声"}[which]);
    }

    /**
     * 弱网卡死自愈：纯在线流连续 6 秒进度不动且非正常缓冲时，保留进度重连一次。
     * 本地文件 / 缓存 / 蓝牙切换引起的短暂停顿都不触发。
     */
    private void checkStall() {
        if (!isPlaying() || !prepared) { lastPosCheck = -1; stallCount = 0; return; }
        Song s = currentSong();
        if (s == null || !s.online || s.usingLocalCopy
                || (s.cachePath != null && !s.cachePath.isEmpty())) {
            lastPosCheck = -1;
            stallCount = 0;
            return;
        }
        int pos = getPosition();
        if (lastPosCheck >= 0 && pos == lastPosCheck && bufferingSinceMs == 0) {
            stallCount++;
            if (stallCount >= 2 && !stallRecoveredKeys.contains(s.cacheKey())) {
                stallRecoveredKeys.add(s.cacheKey());
                stallCount = 0;
                lastPosCheck = -1;
                pendingSeek = pos;
                status("网络卡顿，正在重连…");
                startSong(s);
                return;
            }
        } else {
            stallCount = 0;
        }
        lastPosCheck = pos;
    }

    /** 蓝牙 A2DP 热插拔防抖：接入后延迟 1.5s 关掉可能抢占的 HFP 通话态，恢复立体声 */
    private void setupAudioDeviceMonitor() {
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null || Build.VERSION.SDK_INT < 23) return;
        audioDeviceCallback = new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                boolean a2dp = false;
                for (AudioDeviceInfo d : added) {
                    if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) a2dp = true;
                }
                if (!a2dp) return;
                btRemovedAtMs = 0;   // 2.2s 内重连，取消待执行的暂停
                btAddedAtMs = System.currentTimeMillis();
                mainHandler.postDelayed(() -> {
                    if (btAddedAtMs == 0) return;
                    btAddedAtMs = 0;
                    try {
                        if (audioManager.isBluetoothScoOn()) {
                            audioManager.stopBluetoothSco();
                            audioManager.setMode(AudioManager.MODE_NORMAL);
                            status("已切回蓝牙立体声");
                        }
                    } catch (Throwable ignored) {}
                }, 1500);
            }
            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                btAddedAtMs = 0;
            }
        };
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler);
    }

    public void play() {
        if (player == null) return;
        if (current < 0) { if (!playlist.isEmpty()) playIndex(0); return; }
        if (!player.isPlaying()) {
            // 关键：恢复上次位置后播放器处于 reset(state 0)，此时 start() 只会打日志不抛异常，
            // 导致点播放无反应。必须先重新 setDataSource + prepareAsync。
            if (!prepared) {
                Song s = currentSong();
                // 用 startSong 而不是 startSource：在线歌需要先解析网络直链，
                // 否则 s.path 为空会导致 setDataSource("") 报 ENOENT，播放键无反应
                if (s != null) { startSong(s); return; }
            }
            try {
                player.start();
                pausedByUser = false;
                notifyState();
                updateNotification();
            } catch (Throwable e) {
                Log.e(TAG, "start failed, reloading source", e);
                Song s = currentSong();
                if (s != null) startSong(s);
            }
        }
    }

    public void pause() {
        if (player != null && player.isPlaying()) {
            player.pause();
            pausedByUser = true;
            saveState();
            notifyState();
            updateNotification();
        }
    }

    public void toggle() { if (isPlaying()) pause(); else play(); }

    public void next() {
        if (playlist.isEmpty()) return;
        playIndex((current + 1) % playlist.size());
    }

    public void prev() {
        if (playlist.isEmpty()) return;
        int p = current - 1;
        if (p < 0) p = playlist.size() - 1;
        playIndex(p);
    }

    private void nextAuto() {
        if (playlist.isEmpty()) return;
        if (orderMode == ORDER_SHUFFLE && playlist.size() > 1) {
            int n = current;
            while (n == current) n = random.nextInt(playlist.size());
            playIndex(n);
        } else {
            next();
        }
    }

    public void seekTo(int ms) {
        try { if (player != null) player.seekTo(ms); } catch (Throwable ignored) {}
    }

    public int getPosition() {
        if (!prepared) return 0;
        try { return player != null ? player.getCurrentPosition() : 0; } catch (Throwable e) { return 0; }
    }

    public int getDuration() {
        if (!prepared) return 0;
        try { return player != null ? player.getDuration() : 0; } catch (Throwable e) { return 0; }
    }

    public Song currentSong() {
        return current >= 0 && current < playlist.size() ? playlist.get(current) : null;
    }

    private void notifyState() {
        if (listener != null) listener.onStateChanged(isPlaying(), current);
        syncMediaSession();
    }

    /** 同步媒体会话的元数据与播放状态，供系统媒体控件/通知栏/耳机按键识别 */
    private void syncMediaSession() {
        if (mediaSession == null) return;
        try {
            Song s = currentSong();
            MediaMetadataCompat.Builder meta = new MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, s != null ? s.title : "音乐播放器")
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, s != null ? s.artist : "")
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, s != null ? s.album : "")
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION,
                            player != null && prepared ? player.getDuration() : 0L);
            Bitmap art = loadCover(s);
            if (art != null) meta.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art);
            mediaSession.setMetadata(meta.build());

            int state = isPlaying()
                    ? PlaybackStateCompat.STATE_PLAYING
                    : PlaybackStateCompat.STATE_PAUSED;
            long pos = (player != null && prepared) ? player.getCurrentPosition() : 0L;
            // 红心自定义操作：实心=已收藏，空心=未收藏（供支持的 ROM 显示在媒体卡片）
            int heartIcon = isCurrentFavorite()
                    ? R.drawable.ic_heart_filled : R.drawable.ic_heart_outline;
            PlaybackStateCompat.CustomAction favAction = new PlaybackStateCompat.CustomAction.Builder(
                    "ACTION_FAVORITE", isCurrentFavorite() ? "已喜爱" : "加喜爱", heartIcon).build();
            PlaybackStateCompat.Builder st = new PlaybackStateCompat.Builder()
                    .setState(state, pos, isPlaying() ? 1.0f : 0f)
                    .setActions(PlaybackStateCompat.ACTION_PLAY
                            | PlaybackStateCompat.ACTION_PAUSE
                            | PlaybackStateCompat.ACTION_PLAY_PAUSE
                            | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                            | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackStateCompat.ACTION_SEEK_TO)
                    .addCustomAction(favAction);
            mediaSession.setPlaybackState(st.build());
        } catch (Throwable e) {
            Log.e(TAG, "syncMediaSession failed", e);
        }
    }

    // ===== 播放模式 / 定时 / 续播 / 最近播放 =====
    public int getOrderMode() { return orderMode; }

    public String getOrderName() {
        switch (orderMode) {
            case ORDER_ALL: return "顺序播放";
            case ORDER_SINGLE: return "单曲循环";
            case ORDER_SHUFFLE: return "随机播放";
            case ORDER_LOOP: return "列表循环";
            default: return "顺序播放";
        }
    }

    /** 供界面按钮显示的图标，每种模式一个，切换时肉眼可见 */
    public String getOrderIcon() {
        switch (orderMode) {
            case ORDER_ALL: return "顺";       // 顺序：播完停止
            case ORDER_SINGLE: return "单";     // 单曲循环
            case ORDER_SHUFFLE: return "随";     // 随机
            case ORDER_LOOP: return "循";       // 列表循环
            default: return "顺";
        }
    }

    public void cycleOrder() {
        orderMode = (orderMode + 1) % 4;
        prefs.edit().putInt(K_ORDER, orderMode).apply();
        status("播放模式：" + getOrderName());
    }

    public void setSleepTimer(int minutes) {
        mainHandler.removeCallbacks(sleepRunnable);
        if (minutes > 0) {
            mainHandler.postDelayed(sleepRunnable, minutes * 60 * 1000L);
            status("睡眠定时：" + minutes + " 分钟");
        } else {
            status("睡眠定时已关闭");
        }
    }

    private void addRecent(Song s) {
        if (s == null) return;
        try {
            JSONArray arr = new JSONArray(prefs.getString(K_RECENT, "[]"));
            JSONArray out = new JSONArray();
            out.put(s.toJson());
            String key = s.cacheKey();
            for (int i = 0; i < arr.length() && out.length() < 20; i++) {
                Song old = Song.fromJson(arr.optString(i));
                if (old == null || old.cacheKey().equals(key)) continue;
                out.put(old.toJson());
            }
            prefs.edit().putString(K_RECENT, out.toString()).apply();
        } catch (Throwable e) {
            prefs.edit().putString(K_RECENT, "[" + s.toJson() + "]").apply();
        }
    }

    public List<Song> getRecent() {
        List<Song> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs.getString(K_RECENT, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                Song s = Song.fromJson(arr.optString(i));
                if (s != null) list.add(s);
            }
        } catch (Throwable ignored) {}
        return list;
    }

    public void savePosition() { saveState(); }

    private void saveState() {
        Song s = currentSong();
        if (s == null || prefs == null) return;
        if (pendingSeek > 0 && !isPlaying()) return;
        prefs.edit()
                .putString(K_LAST_SONG, s.toJson().toString())
                .putInt(K_LAST_POS, Math.max(0, getPosition()))
                .apply();
    }

    /** Activity 扫描完本地歌曲后调用，恢复上次播放位置 */
    public void restoreLast() {
        Song last = Song.fromJson(prefs.getString(K_LAST_SONG, null));
        if (last == null) return;
        int idx = findSong(playlist, last);
        if (idx < 0) {
            List<Song> recent = getRecent();
            if (recent.isEmpty()) return;
            playlist.clear();
            playlist.addAll(recent);
            idx = findSong(playlist, last);
        }
        if (idx < 0) return;
        current = idx;
        // 关键：current 指向新扫描列表里已按文件名修正歌名的 Song，
        // 并把修正后的信息写回缓存，避免继续显示旧的“磨坊…”标签
        saveState();
        pendingSeek = prefs.getInt(K_LAST_POS, 0);
        try { player.reset(); } catch (Throwable ignored) {}
        // 关键：reset 后播放器回到初始态，必须同步把 prepared 置 false，
        // 否则 play() 误以为已就绪而直接 start()，在 state 0 下静默失败（播放键无反应）
        prepared = false;
        updateNotification();
        status("已恢复上次播放位置，点播放继续");
    }

    private static int findSong(List<Song> list, Song target) {
        if (target == null) return -1;
        // 本地歌按文件路径匹配最稳：歌名/歌手被修正后 cacheKey 会变，路径不会
        if (!target.online && target.path != null && !target.path.isEmpty()) {
            for (int i = 0; i < list.size(); i++) {
                Song s = list.get(i);
                if (!s.online && target.path.equals(s.path)) return i;
            }
        }
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).cacheKey().equals(target.cacheKey())) return i;
        }
        return -1;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String a = intent.getAction();
            if (ACTION_NEXT.equals(a)) next();
            else if (ACTION_PREV.equals(a)) prev();
            else if (ACTION_TOGGLE.equals(a)) toggle();
        }
        updateNotification();
        return START_STICKY;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "音乐播放",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("后台音乐播放控制");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void updateNotification() {
        syncMediaSession();
        Song s = currentSong();
        String title = s != null ? s.title : "音乐播放器";
        String sub = s != null ? s.artist : "";
        Intent open = new Intent(this, PlayerActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent favPi = pending(ACTION_FAVORITE, 4);
        PendingIntent prevPi = pending(ACTION_PREV, 1);
        PendingIntent playPi = pending(ACTION_TOGGLE, 2);
        PendingIntent nextPi = pending(ACTION_NEXT, 3);
        boolean fav = isCurrentFavorite();

        // 关键：不用 MediaStyle + 不关联 MediaSession token。
        // OPPO/一加等 ROM 会把 MediaStyle 通知强行渲染成固定的三键媒体卡片，
        // 吞掉 App 自定义的红心 action。改成普通通知即可让红心作为普通按钮显示。
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_music)
                .setContentTitle(title)
                .setContentText(sub)
                .setContentIntent(pi)
                .setOngoing(isPlaying())
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        Bitmap cover = loadCover(s);
        if (cover != null) b.setLargeIcon(cover);
        // 红心放第一位，保证折叠通知栏也能看到；实心=已收藏，空心=未收藏
        b.addAction(new NotificationCompat.Action(
                fav ? R.drawable.ic_heart_filled : R.drawable.ic_heart_outline,
                fav ? "已喜爱" : "加喜爱", favPi));
        b.addAction(new NotificationCompat.Action(android.R.drawable.ic_media_previous, "上一首", prevPi));
        b.addAction(new NotificationCompat.Action(
                isPlaying() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                isPlaying() ? "暂停" : "播放", playPi));
        b.addAction(new NotificationCompat.Action(android.R.drawable.ic_media_next, "下一首", nextPi));
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            startForeground(1001, n);
        } else {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(1001, n);
        }
    }

    private PendingIntent pending(String action, int req) {
        Intent i = new Intent(action).setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(this, req, i, flags);
    }

    private Bitmap loadCover(Song s) {
        if (s == null || s.albumId <= 0) return null;
        try {
            android.net.Uri uri = android.content.ContentUris.appendId(
                    MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI.buildUpon(), s.albumId).build();
            Bitmap bm = MediaStore.Images.Media.getBitmap(getContentResolver(), uri);
            int max = 128;
            float scale = Math.min(1f, (float) max / Math.max(bm.getWidth(), bm.getHeight()));
            return Bitmap.createScaledBitmap(bm,
                    Math.max(1, (int) (bm.getWidth() * scale)),
                    Math.max(1, (int) (bm.getHeight() * scale)), true);
        } catch (Throwable e) { return null; }
    }

    @Override public void onDestroy() {
        mainHandler.removeCallbacks(saveRunnable);
        mainHandler.removeCallbacks(sleepRunnable);
        saveState();
        try { unregisterReceiver(receiver); } catch (Throwable ignored) {}
        if (audioManager != null && audioDeviceCallback != null) {
            try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback); } catch (Throwable ignored) {}
        }
        try { probeExecutor.shutdownNow(); } catch (Throwable ignored) {}
        if (equalizer != null) { try { equalizer.release(); } catch (Throwable ignored) {} }
        if (loudnessEnhancer != null) { try { loudnessEnhancer.release(); } catch (Throwable ignored) {} }
        if (mediaSession != null) mediaSession.release();
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }
}
