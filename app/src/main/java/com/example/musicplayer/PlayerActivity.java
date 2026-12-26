package com.example.musicplayer;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.Log;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.ScrollView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import android.util.LruCache;

/** 主界面：仿网站播放器（4 tab + 列表 + 底部播控），本地/在线音乐、歌词 */
public class PlayerActivity extends AppCompatActivity
        implements PlaybackService.ProgressListener, SeekBar.OnSeekBarChangeListener {

    private static final String TAG = "PlayerActivity";
    private static final String PREF = "music_prefs";
    private static final String LRC_KEY_PREFIX = "lrc_v3_";
    private static final String K_FAVORITES = "favorites_songs";
    private static final String K_SEARCH_HISTORY = "search_history";
    private static final String K_LAST_SEARCH = "last_search";
    private static final int REQ_PERM = 100;
    // 转屏保存 key
    private static final String S_TAB = "sv_tab", S_FAV_MODE = "sv_fav_mode";
    private static final String S_SEARCH_TEXT = "sv_search_text", S_SEARCH_RESULTS = "sv_search_results";
    // 顶部 3 个入口：播放列表 / 歌单列表 / 搜索（本地音乐与喜爱并入播放列表页）
    private static final int TAB_LIST = 0, TAB_SHEETS = 1, TAB_SEARCH = 2;
    private static final int TAB_PLAYING = 3;   // 无顶部入口，由底部封面点击进入

    private final ExecutorService imagePool = Executors.newFixedThreadPool(2);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> coverCache = new LruCache<>(60);

    private PlaybackService service;
    private SharedPreferences prefs;
    private AudioSpec currentSpec;   // 实播解码规格，来自服务后台探测
    private VinylView vinylView;     // 黑胶唱片封面（可开关）
    private boolean vinylOn = false;

    private LinearLayout root;
    private TextView tvTitle, tvArtist, tvCur, tvDur, lyricView, lyricStatus;
    private ImageView cover;      // 底部控制面板里的封面缩略图：点击进入"正在播放"
    private TextView miniSong;    // 底部封面右侧的当前歌名
    private SeekBar seekBar;
    private Button btnPlay;

    private final View[] tabLabels = new View[3];   // 顶部3个：播放列表/歌单 TextView，搜索 ImageView
    private View pagePlaying, pageList, pageSheets, pageSearch;  // 4 个内容页
    private float swipeX = 0, swipeY = 0;          // 内容区左右滑动起点
    private boolean swiping = false;               // 已判定为横向滑动，拦截后续事件给子View
    private int currentTab = TAB_LIST;

    private ListView lvSongs, lvSheets, lvSearch;
    private TextView tvListName;
    private EditText etSearch;
    private SongAdapter songAdapter;
    private BaseAdapter sheetAdapter;
    private final List<Object> sheetRows = new ArrayList<>();   // String 分类头 / MusicApi.Playlist
    private SongAdapter searchAdapter;
    private final List<Song> searchResults = new ArrayList<>();
    private List<MusicApi.Playlist> sheets = new ArrayList<>();
    private final List<Song> favorites = new ArrayList<>();   // 我的喜爱
    private TextView btnFavorite;
    private ImageView btnDownload;
    private final java.util.Set<String> downloadingKeys = new java.util.HashSet<>();
    private boolean favoritesMode = false;   // 当前播放列表是否为"我的喜爱"

    private Lrc currentLrc;
    private int lastLyricLine = -2;
    private int lastLyricBucket = -1;
    // 歌词增量刷新缓存：避免每一档进度都重建整段文本导致卡顿
    private SpannableString cachedLyricText;
    private ForegroundColorSpan[] litSpans;
    private int[] litStarts;
    private int litShown = 0;
    private boolean seeking = false;
    private String lyricCacheKey = "";
    private String lyricSource = "";
    private int lyricOffsetMs = 0;
    private boolean night = false;
    private Bitmap lastCoverBitmap = null;   // 当前封面，供汽水黑主题按封面取色
    private long statusUntil = 0;
    private Uri pendingOpenUri = null;   // 从文件管理器点开音频文件时传入

    /** 遥控器媒体键 -> 播放控制（电视 / 盒子 / 投影仪上用方向键 + 确认键操作界面） */
    private final TvSupport.Keys tvKeys = new TvSupport.Keys() {
        @Override public void togglePlay() { if (service != null) service.toggle(); }
        @Override public void next() { if (service != null) service.next(); }
        @Override public void prev() { if (service != null) service.prev(); }
        @Override public void seekBy(int ms) {
            if (service == null) return;
            int dur = service.getDuration();
            int pos = service.getPosition() + ms;
            service.seekTo(Math.max(0, dur > 0 ? Math.min(dur, pos) : pos));
        }
        @Override public void openMenu() { showMoreDialog(); }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder b) {
            service = ((PlaybackService.Bind) b).getService();
            service.setListener(PlayerActivity.this);
            onServiceReady();
        }
        @Override public void onServiceDisconnected(ComponentName name) { service = null; }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MusicApi.init(this);
        prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        // 升级到汽水黑主题：仅首次迁移一次，用户之后可自由切回旧主题
        if (!prefs.getBoolean("soda_migrated", false)) {
            prefs.edit().putBoolean("soda_migrated", true)
                    .putInt(ThemeManager.KEY, ThemeManager.SODA)
                    .putBoolean("night_mode", false).apply();
        }
        night = prefs.getBoolean("night_mode", false);
        ThemeManager.get(this);            // 读取已保存主题
        ThemeManager.setNight(night);
        lyricOffsetMs = prefs.getInt("lyric_offset_ms", 0);
        loadFavorites();

        setContentView(R.layout.activity_player);
        bindViews();
        TvSupport.install(this);   // 遥控器焦点 / 媒体键 / 电视字号（须在 bindViews 之后）
        applyNight();
        // 转屏重建：恢复之前所在的页面与搜索状态（播放由 Service 承载，不受影响）
        final int restoreTab = savedInstanceState == null ? TAB_LIST
                : savedInstanceState.getInt(S_TAB, TAB_LIST);
        if (savedInstanceState != null) {
            favoritesMode = savedInstanceState.getBoolean(S_FAV_MODE, false);
            String lastQ = savedInstanceState.getString(S_SEARCH_TEXT, "");
            etSearch.setText(lastQ);
            String rawResults = savedInstanceState.getString(S_SEARCH_RESULTS, null);
            if (rawResults != null) {
                searchResults.clear();
                try {
                    org.json.JSONArray arr = new org.json.JSONArray(rawResults);
                    for (int i = 0; i < arr.length(); i++) {
                        Song s = Song.fromJson(arr.optString(i));
                        if (s != null) searchResults.add(s);
                    }
                } catch (Throwable ignored) {}
                searchAdapter.notifyDataSetChanged();
            }
        }
        switchTab(restoreTab);
        requestPermissionsThenScan();

        // 系统返回键/手势：在歌词页(正在播放)时先回到播放列表，而不是退出应用
        getOnBackPressedDispatcher().addCallback(this,
                new androidx.activity.OnBackPressedCallback(true) {
                    @Override public void handleOnBackPressed() {
                        if (currentTab == TAB_PLAYING) {
                            switchTab(TAB_LIST);
                        } else {
                            finish();
                        }
                    }
                });

        // 从文件管理器/其他 App 点开音频文件
        Intent incoming = getIntent();
        if (incoming != null && Intent.ACTION_VIEW.equals(incoming.getAction())
                && incoming.getData() != null) {
            pendingOpenUri = incoming.getData();
        }

        Intent i = new Intent(this, PlaybackService.class);
        startService(i);
        bindService(i, conn, Context.BIND_AUTO_CREATE);
    }

    /** 转屏/配置变更：保存当前页与搜索状态，重建后原样恢复 */
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(S_TAB, currentTab);
        out.putBoolean(S_FAV_MODE, favoritesMode);
        if (etSearch != null) out.putString(S_SEARCH_TEXT, etSearch.getText().toString());
        if (!searchResults.isEmpty()) {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Song s : searchResults) arr.put(s.toJson().toString());
            out.putString(S_SEARCH_RESULTS, arr.toString());
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                && intent.getData() != null) {
            pendingOpenUri = intent.getData();
            if (service != null) openExternalAudio();
        }
    }

    /** 播放从外部传入的单个音频文件 */
    private void openExternalAudio() {
        if (service == null || pendingOpenUri == null) return;
        Uri uri = pendingOpenUri;
        pendingOpenUri = null;
        String name = "外部音乐";
        String path = uri.toString();
        // 尽量从 Uri 里取出显示名
        try {
            String[] proj = {MediaStore.MediaColumns.DISPLAY_NAME};
            android.database.Cursor cur = getContentResolver().query(uri, proj, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                String dn = cur.getString(cur.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME));
                if (dn != null && !dn.isEmpty()) name = dn.replaceAll("\\.[^.]+$", "");
                cur.close();
            }
            if (name.equals("外部音乐") && path.contains("/")) {
                String last = path.substring(path.lastIndexOf('/') + 1);
                if (!last.isEmpty()) name = last.replaceAll("\\.[^.]+$", "");
            }
        } catch (Throwable ignored) {}
        Song s = new Song(0, name, "本地文件", "外部音频", 0, path, 0);
        List<Song> one = new ArrayList<>();
        one.add(s);
        service.setPlaylist(one);
        service.playIndex(0);
        switchTab(TAB_PLAYING);
        Toast.makeText(this, "正在播放：" + name, Toast.LENGTH_SHORT).show();
    }

    private void bindViews() {
        root = findViewById(R.id.root);
        tvTitle = findViewById(R.id.tvTitle);
        tvArtist = findViewById(R.id.tvArtist);
        tvCur = findViewById(R.id.tvCur);
        tvDur = findViewById(R.id.tvDur);
        lyricView = findViewById(R.id.lyricView);
        lyricStatus = findViewById(R.id.lyricStatus);
        cover = findViewById(R.id.cover);
        // 黑胶唱片：把方形封面裁成圆形
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cover.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    int s = Math.min(view.getWidth(), view.getHeight());
                    outline.setOval(0, 0, s, s);
                }
            });
            cover.setClipToOutline(true);
        }
        seekBar = findViewById(R.id.seekBar);
        btnPlay = findViewById(R.id.btnPlay);
        vinylView = findViewById(R.id.vinylView);
        vinylOn = prefs.getBoolean("vinyl_on", false);
        if (vinylView != null) {
            vinylView.setVisibility(vinylOn ? View.VISIBLE : View.GONE);
            vinylView.setOnClickListener(v -> {
                vinylOn = !vinylOn;
                prefs.edit().putBoolean("vinyl_on", vinylOn).apply();
                vinylView.setVisibility(vinylOn ? View.VISIBLE : View.GONE);
                Toast.makeText(this, vinylOn ? "黑胶唱片已显示" : "已隐藏黑胶", Toast.LENGTH_SHORT).show();
            });
        }

        tabLabels[0] = findViewById(R.id.btnList);
        tabLabels[1] = findViewById(R.id.btnCategory);
        tabLabels[2] = findViewById(R.id.btnSearch);
        pagePlaying = findViewById(R.id.pagePlaying);
        pageList = findViewById(R.id.pageList);
        pageSheets = findViewById(R.id.pageSheets);
        pageSearch = findViewById(R.id.pageSearch);
        miniSong = findViewById(R.id.miniSong);

        lvSongs = findViewById(R.id.lvSongs);
        lvSheets = findViewById(R.id.lvSheets);
        lvSearch = findViewById(R.id.lvSearch);
        tvListName = findViewById(R.id.tvListName);
        etSearch = findViewById(R.id.etSearch);
        etSearch.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN)) {
                doSearch();
                return true;
            }
            return false;
        });
        historyRow = findViewById(R.id.historyRow);

        songAdapter = new SongAdapter(new ArrayList<>());
        lvSongs.setAdapter(songAdapter);
        sheetAdapter = new BaseAdapter() {
            @Override public int getCount() { return sheetRows.size(); }
            @Override public Object getItem(int position) { return sheetRows.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public boolean isEnabled(int position) { return getItem(position) instanceof MusicApi.Playlist; }

            @Override public View getView(int position, View cv, ViewGroup parent) {
                Object item = getItem(position);
                if (item instanceof String) {
                    View v = cv instanceof TextView ? cv
                            : LayoutInflater.from(PlayerActivity.this).inflate(R.layout.item_sheet_header, parent, false);
                    ((TextView) v).setText((String) item);
                    ((TextView) v).setTextColor(ThemeManager.accent(PlayerActivity.this));
                    TvSupport.scaleItem(v);
                    return v;
                }
                View v = cv != null && cv.findViewById(R.id.tvSheetName) != null ? cv
                        : LayoutInflater.from(PlayerActivity.this).inflate(R.layout.item_sheet, parent, false);
                MusicApi.Playlist p = (MusicApi.Playlist) item;
                TextView name = v.findViewById(R.id.tvSheetName);
                TextView count = v.findViewById(R.id.tvSheetCount);
                name.setText(p.name);
                name.setTextColor(ThemeManager.textMain(PlayerActivity.this));
                count.setText(p.count > 0 ? p.count + "首" : "");
                count.setTextColor(ThemeManager.textSub(PlayerActivity.this));
                TvSupport.scaleItem(v);
                return v;
            }
        };
        lvSheets.setAdapter(sheetAdapter);
        searchAdapter = new SongAdapter(searchResults);
        lvSearch.setAdapter(searchAdapter);

        // 顶部 tab 直接切页；本地音乐/我的喜爱已并入播放列表页
        for (int i = 0; i < 3; i++) {
            final int tab = i;
            tabLabels[i].setOnClickListener(v -> switchTab(tab));
        }

        // 内容区左右滑动切换页面（正在播放 ↔ 播放列表 ↔ 歌单列表 ↔ 歌曲搜索）
        setupSwipe();

        seekBar.setOnSeekBarChangeListener(this);
        btnPlay.setOnClickListener(v -> { if (service != null) service.toggle(); });
        findViewById(R.id.btnPrev).setOnClickListener(v -> { if (service != null) service.prev(); });
        findViewById(R.id.btnNext).setOnClickListener(v -> { if (service != null) service.next(); });
        findViewById(R.id.btnOrder).setOnClickListener(v -> {
            if (service == null) return;
            service.cycleOrder();
            updateOrderButton();
            Toast.makeText(this, "播放模式：" + service.getOrderName(), Toast.LENGTH_SHORT).show();
            statusUntil = 0; // 取消短暂屏蔽，让状态栏立刻显示新模式
            refreshStatus();
        });
        findViewById(R.id.btnMore).setOnClickListener(v -> showMoreDialog());
        findViewById(R.id.btnMatch).setOnClickListener(v -> showManualMatch());
        // 底部封面即「正在播放」入口：点击进入歌词页
        cover.setOnClickListener(v -> switchTab(TAB_PLAYING));

        findViewById(R.id.btnRescan).setOnClickListener(v -> {
            requestPermissionsThenScan();
            Toast.makeText(this, "正在重新扫描本地歌曲…", Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.btnPlayAll).setOnClickListener(v -> {
            if (service == null || service.getPlaylist().isEmpty()) {
                Toast.makeText(this, "还没有歌曲", Toast.LENGTH_SHORT).show(); return;
            }
            service.playIndex(0);
        });

        // 本地音乐入口：歌单列表页顶部按钮
        findViewById(R.id.btnLocalMusic).setOnClickListener(v -> openLocalMusic());
        // 我的喜爱入口
        findViewById(R.id.btnFavorites).setOnClickListener(v -> openFavorites());
        // 播放列表页列表头：喜爱模式下点标题回到喜爱，否则回本地音乐
        tvListName.setOnClickListener(v -> { if (favoritesMode) openFavorites(); else openLocalMusic(); });
        // 正在播放页爱心按钮：加入/移出我的喜爱
        btnFavorite = findViewById(R.id.btnFavorite);
        btnFavorite.setOnClickListener(v -> toggleFavorite());
        // 网盘下载按钮：查夸克网盘高音质分享链接，跳浏览器打开
        btnDownload = findViewById(R.id.btnDownload);
        btnDownload.setOnClickListener(v -> onQuarkClick());

        lvSongs.setOnItemClickListener((p, v, pos, id) -> {
            if (service == null || pos >= service.getPlaylist().size()) return;
            service.playIndex(pos);
        });
        // 长按列表项：收藏/取消管理（放在 ListView 层，避免 item 变 clickable 吞掉单击）
        lvSongs.setOnItemLongClickListener((p, v, pos, id) -> {
            if (service == null || pos >= service.getPlaylist().size()) return true;
            final Song song = service.getPlaylist().get(pos);
            final boolean fav = isFavorite(song);
            String[] opts = new String[]{"播放这首歌",
                    fav ? "♥ 从我的喜爱移除" : "♡ 加入我的喜爱", "✕ 从列表移除"};
            new AlertDialog.Builder(PlayerActivity.this).setTitle(song.title)
                    .setItems(opts, (d, which) -> {
                        if (which == 0) {
                            service.playIndex(pos);
                        } else if (which == 2) {
                            // 只从当前播放队列移除，不删本地文件/喜爱/缓存
                            service.removeFromPlaylist(pos);
                            refreshSongAdapter();   // adapter 是队列的副本，需重建而非仅 notify
                            refreshStatus();
                            Toast.makeText(PlayerActivity.this, "已从列表移除", Toast.LENGTH_SHORT).show();
                        } else {
                            if (fav) {
                                removeFavoriteByKey(song.cacheKey());
                                saveFavorites();
                                if (favoritesMode) { openFavorites(); }
                                Toast.makeText(PlayerActivity.this, "已从我的喜爱移除", Toast.LENGTH_SHORT).show();
                            } else {
                                favorites.add(0, song);
                                saveFavorites();
                                Toast.makeText(PlayerActivity.this, "已加入我的喜爱 ♥", Toast.LENGTH_SHORT).show();
                                // 在线歌加入喜爱时自动缓存到本地
                                if (song.online && !AudioCache.isCached(PlayerActivity.this, song))
                                    downloadSong(song, true);
                            }
                            songAdapter.notifyDataSetChanged();
                            updateFavoriteButton();
                            if (service != null) service.refreshNotification();  // 同步通知栏红心
                        }
                    }).show();
            return true;
        });
        lvSheets.setOnItemClickListener((p, v, pos, id) -> {
            if (pos >= sheetRows.size()) return;
            Object item = sheetRows.get(pos);
            if (item instanceof MusicApi.Playlist) loadSheet((MusicApi.Playlist) item);
        });
        lvSearch.setOnItemClickListener((p, v, pos, id) -> {
            if (service == null || pos >= searchResults.size()) return;
            service.setPlaylist(new ArrayList<>(searchResults));
            service.playIndex(pos);
            switchTab(TAB_PLAYING);
        });
        findViewById(R.id.btnSearchAll).setOnClickListener(v -> doSearch());
        findViewById(R.id.btnClearHistory).setOnClickListener(v -> {
            searchHistory.clear();
            prefs.edit().putString(K_SEARCH_HISTORY, "").apply();
            renderSearchHistory();
            Toast.makeText(this, "搜索历史已清除", Toast.LENGTH_SHORT).show();
        });
        loadSearchHistory();
    }

    private void switchTab(int tab) {
        currentTab = tab;
        // 正在播放页不在顶部 tab 中，进入时顶部不高亮任何一个
        pagePlaying.setVisibility(tab == TAB_PLAYING ? View.VISIBLE : View.GONE);
        pageList.setVisibility(tab == TAB_LIST ? View.VISIBLE : View.GONE);
        pageSheets.setVisibility(tab == TAB_SHEETS ? View.VISIBLE : View.GONE);
        pageSearch.setVisibility(tab == TAB_SEARCH ? View.VISIBLE : View.GONE);
        for (int i = 0; i < 3; i++) {
            boolean sel = (i == tab);
            if (tabLabels[i] instanceof TextView) {
                ((TextView) tabLabels[i]).setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
            } else if (tabLabels[i] instanceof ImageView) {
                ((ImageView) tabLabels[i]).setColorFilter(sel
                        ? ThemeManager.accent(this) : ThemeManager.textMain(this));
            }
            tabLabels[i].setBackground(ThemeManager.tabBg(this, sel));
            TvSupport.highlight(tabLabels[i]);  // tab 背景重设后补回遥控器焦点描边
        }
        if (tab == TAB_LIST) refreshSongAdapter();
        if (tab == TAB_SHEETS && sheets.isEmpty()) loadSheets();
    }

    /** 记录内容区滑动起点（实际切 tab 在 dispatchTouchEvent 里做，保证能拿到完整手势） */
    private void setupSwipe() {
        // 仅保留方法占位；手势在 dispatchTouchEvent 统一处理
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getAction();
        if (action == MotionEvent.ACTION_DOWN) {
            swipeX = ev.getRawX(); swipeY = ev.getRawY(); swiping = false;
        }
        // 已判定为横向滑动：拦截事件不给子 View（避免列表长按/点击被触发），
        // 并主动给子 View 发一次 CANCEL 取消可能已经开始的长按。
        if (swiping) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                swiping = false; swipeX = 0;
            }
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE && swipeX != 0) {
            View area = findViewById(R.id.contentArea);
            if (area != null) {
                int[] loc = new int[2];
                area.getLocationOnScreen(loc);
                float y = ev.getRawY();
                if (y >= loc[1] && y <= loc[1] + area.getHeight()) {
                    float dx = ev.getRawX() - swipeX, dy = ev.getRawY() - swipeY;
                    if (Math.abs(dx) > Math.abs(dy) * 1.5f && Math.abs(dx) > 80) {
                        // 发 CANCEL 给子 View 取消长按，然后拦截本次手势
                        MotionEvent cancel = MotionEvent.obtain(ev);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                        swiping = true;
                        // 正在播放页不在滑动序列里：从它右滑回到播放列表
                        if (currentTab == TAB_PLAYING) {
                            if (dx > 0) switchTab(TAB_LIST);
                        } else if (dx < 0 && currentTab < TAB_SEARCH) {
                            switchTab(currentTab + 1);
                        } else if (dx > 0 && currentTab > TAB_LIST) {
                            switchTab(currentTab - 1);
                        }
                        return true;
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    /** 遥控器媒体键；方向键 / 确认键交给系统焦点机制（控件已可聚焦） */
    @Override public boolean dispatchKeyEvent(KeyEvent ev) {
        boolean typing = getCurrentFocus() instanceof EditText;
        if (TvSupport.onKey(tvKeys, ev, typing)) return true;
        return super.dispatchKeyEvent(ev);
    }

    private void requestPermissionsThenScan() {
        boolean ok;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ok = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            if (!ok) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.READ_MEDIA_AUDIO,
                                Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM);
                return;
            }
        } else {
            ok = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            if (!ok) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PERM);
                return;
            }
        }
        doScan();
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_PERM) doScan();
    }

    private void doScan() {
        List<Song> songs = MusicScanner.scan(this);
        if (service != null) {
            service.setLocalLibrary(songs);   // 同步本地库，供在线歌匹配高音质版
            service.setPlaylist(songs);
            service.restoreLast();
        }
        tvListName.setText("当前歌单 ▸ 本地音乐 (" + songs.size() + ")");
        favoritesMode = false;
        refreshSongAdapter();
        if (songs.isEmpty()) lyricView.setText("没找到本地音乐文件\n点「歌曲搜索」可在线收听");
        refreshStatus();
    }

    /** 切回本地音乐：重新扫描、替换播放列表并跳到播放列表页 */
    private void openLocalMusic() {
        List<Song> songs = MusicScanner.scan(this);
        if (songs.isEmpty()) {
            Toast.makeText(this, "没找到本地音乐，请把歌曲放进「原音乐」文件夹", Toast.LENGTH_LONG).show();
            return;
        }
        if (service != null) {
            service.setLocalLibrary(songs);   // 同步本地库
            service.setPlaylist(songs);
        }
        tvListName.setText("当前歌单 ▸ 本地音乐 (" + songs.size() + ")");
        refreshSongAdapter();
        switchTab(TAB_LIST);
        favoritesMode = false;
        Toast.makeText(this, "已载入 " + songs.size() + " 首本地音乐", Toast.LENGTH_SHORT).show();
    }

    // ===== 我的喜爱 =====
    private void loadFavorites() {
        favorites.clear();
        String raw = prefs.getString(K_FAVORITES, null);
        if (raw == null || raw.isEmpty()) return;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                Song s = Song.fromJson(arr.optString(i));
                if (s != null) favorites.add(s);
            }
        } catch (Throwable ignored) {}
    }

    private void saveFavorites() {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (Song s : favorites) arr.put(s.toJson().toString());
        prefs.edit().putString(K_FAVORITES, arr.toString()).apply();
    }

    private boolean isFavorite(Song s) {
        if (s == null) return false;
        String key = s.cacheKey();
        for (Song f : favorites) if (f.cacheKey().equals(key)) return true;
        return false;
    }

    /** 点心爱心：加入或移出我的喜爱 */
    private void toggleFavorite() {
        if (service == null || service.currentSong() == null) {
            Toast.makeText(this, "还没有正在播放的歌曲", Toast.LENGTH_SHORT).show();
            return;
        }
        Song s = service.currentSong();
        if (isFavorite(s)) {
            removeFavoriteByKey(s.cacheKey());
            saveFavorites();
            updateFavoriteButton();
            Toast.makeText(this, "已从我的喜爱移除", Toast.LENGTH_SHORT).show();
        } else {
            favorites.add(0, s);
            saveFavorites();
            updateFavoriteButton();
            Toast.makeText(this, "已加入我的喜爱 ♥", Toast.LENGTH_SHORT).show();
            // 在线歌加入喜爱时自动缓存到本地
            if (s.online && !AudioCache.isCached(this, s)) downloadSong(s, true);
        }
        if (service != null) service.refreshNotification();  // 同步通知栏红心
    }

    /** 按 cacheKey 移除喜爱歌曲 */
    private void removeFavoriteByKey(String key) {
        for (int i = 0; i < favorites.size(); i++) {
            if (favorites.get(i).cacheKey().equals(key)) { favorites.remove(i); return; }
        }
    }

    /** 刷新爱心按钮显示状态：实心红=已收藏，空心白=未收藏 */
    private void updateFavoriteButton() {
        if (btnFavorite == null) return;
        Song s = service != null ? service.currentSong() : null;
        boolean fav = isFavorite(s);
        btnFavorite.setText(fav ? "♥ 我的喜爱" : "♡ 我的喜爱");
        btnFavorite.setTextColor(fav ? ThemeManager.heart(this) : ThemeManager.textMain(this));
        btnFavorite.setBackground(ThemeManager.chip(this));
    }

    // ===== 夸克网盘高音质下载入口 =====
    /** 刷新按钮：本地歌隐藏；在线歌显示云盘下载图标（自动缓存仍在后台进行，不再用此按钮表示） */
    private void updateDownloadButton(Song s) {
        if (btnDownload == null) return;
        if (s == null || !s.online) {
            btnDownload.setVisibility(View.GONE);
            return;
        }
        btnDownload.setVisibility(View.VISIBLE);
        btnDownload.setBackground(ThemeManager.chip(this));
        btnDownload.setImageResource(R.drawable.ic_quark);
        // 云图标保留自身配色（白+绿），不着色，任何主题下都清晰
        btnDownload.setColorFilter(null);
    }

    /** 点击网盘按钮：查夸克高音质链接，跳浏览器打开（用户自行转存/下载） */
    private void onQuarkClick() {
        if (service == null || service.currentSong() == null) {
            Toast.makeText(this, "还没有正在播放的歌曲", Toast.LENGTH_SHORT).show();
            return;
        }
        final Song s = service.currentSong();
        if (!s.online) {
            Toast.makeText(this, "本地歌曲无需网盘下载", Toast.LENGTH_SHORT).show();
            return;
        }
        setStatus("正在查询夸克网盘…");
        MusicApi.lookupQuark(s, (url, err) -> {
            if (url == null) {
                Toast.makeText(this, err == null ? "没找到网盘资源" : err, Toast.LENGTH_SHORT).show();
                setStatus("在线 · 暂无夸克资源");
                return;
            }
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                setStatus("已打开夸克网盘 · 高品质下载");
            } catch (Throwable e) {
                Toast.makeText(this, "打开浏览器失败，请安装浏览器", Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** 下载在线歌到本地；auto=true 表示由"加入喜爱"自动触发 */
    private void downloadSong(final Song s, final boolean auto) {
        final String key = s.cacheKey();
        synchronized (downloadingKeys) {
            if (downloadingKeys.contains(key)) return;
            downloadingKeys.add(key);
        }
        updateDownloadButton(s);
        if (!auto) setStatus("正在下载：" + s.title);
        AudioCache.download(this, s, new AudioCache.Callback() {
            @Override public void onProgress(int percent) {
                if (!auto) setStatus("正在下载：" + s.title + " " + percent + "%");
            }
            @Override public void onDone(String path) {
                synchronized (downloadingKeys) { downloadingKeys.remove(key); }
                s.cachePath = path;
                // 同步缓存路径到喜爱/最近列表，保证重启后也能命中
                for (Song f : favorites) if (f.cacheKey().equals(key)) f.cachePath = path;
                if (service != null) {
                    for (Song p : service.getPlaylist()) if (p.cacheKey().equals(key)) p.cachePath = path;
                }
                saveFavorites();
                if (service != null) service.savePosition();
                updateDownloadButton(s);
                setStatus("已缓存：" + s.title);
                Toast.makeText(PlayerActivity.this,
                        auto ? "已加入喜爱，并缓存到本地可离线听" : "已下载到本地，可离线播放",
                        Toast.LENGTH_SHORT).show();
            }
            @Override public void onFail(String err) {
                synchronized (downloadingKeys) { downloadingKeys.remove(key); }
                updateDownloadButton(s);
                if (!auto) setStatus("下载失败：" + err);
            }
        });
    }

    /** 打开"我的喜爱"列表作为播放列表 */
    private void openFavorites() {
        if (favorites.isEmpty()) {
            Toast.makeText(this, "还没有喜爱的歌，听歌时点爱心 ♡ 添加", Toast.LENGTH_LONG).show();
            return;
        }
        List<Song> copy = new ArrayList<>(favorites);
        if (service != null) service.setPlaylist(copy);
        tvListName.setText("当前歌单 ▸ 我的喜爱 (" + copy.size() + ")");
        refreshSongAdapter();
        switchTab(TAB_LIST);
        favoritesMode = true;
        Toast.makeText(this, "已载入 " + copy.size() + " 首喜爱的歌", Toast.LENGTH_SHORT).show();
    }

    private void onServiceReady() {
        if (service == null) return;
        if (pendingOpenUri != null) {
            openExternalAudio();
            return;
        }
        if (service.getPlaylist().isEmpty()) doScan();
        else {
            // 播放列表非空（如冷启动恢复在线歌单）时，也要独立扫描本地库供高音质匹配
            List<Song> local = MusicScanner.scan(this);
            service.setLocalLibrary(local);
        }
        refreshSongAdapter();
        Song s = service.currentSong();
        if (s != null) updateSongUI(s);
        updateOrderButton();
        refreshStatus();
    }

    /** 让播放模式按钮图标跟随当前模式，切换时肉眼可见 */
    private void updateOrderButton() {
        View b = findViewById(R.id.btnOrder);
        if (b == null || service == null) return;
        // 用矢量图案图标，四种模式风格统一，不依赖系统 emoji 字体
        if (b instanceof android.widget.ImageView) {
            android.widget.ImageView iv = (android.widget.ImageView) b;
            int m = service.getOrderMode();
            if (m == PlaybackService.ORDER_SINGLE) iv.setImageResource(R.drawable.ic_order_single);
            else if (m == PlaybackService.ORDER_SHUFFLE) iv.setImageResource(R.drawable.ic_order_shuffle);
            else if (m == PlaybackService.ORDER_LOOP) iv.setImageResource(R.drawable.ic_order_loop);
            else iv.setImageResource(R.drawable.ic_order_seq);
        } else if (b instanceof Button) {
            // 兼容旧布局（Button）：清掉文字，用矢量图作为顶部/中心 drawable
            Button btn = (Button) b;
            btn.setText("");
            int m = service.getOrderMode();
            int icon = R.drawable.ic_order_seq;
            if (m == PlaybackService.ORDER_SINGLE) icon = R.drawable.ic_order_single;
            else if (m == PlaybackService.ORDER_SHUFFLE) icon = R.drawable.ic_order_shuffle;
            else if (m == PlaybackService.ORDER_LOOP) icon = R.drawable.ic_order_loop;
            android.graphics.drawable.Drawable d = androidx.core.content.ContextCompat.getDrawable(this, icon);
            if (d != null) d.setBounds(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
            btn.setCompoundDrawables(null, null, d, null);
        }
    }

    private void refreshSongAdapter() {
        if (songAdapter == null) return;
        songAdapter.clear();
        if (service != null) songAdapter.addAll(service.getPlaylist());
        songAdapter.notifyDataSetChanged();
    }

    private void loadSheets() {
        sheets = MusicApi.sheets();
        sheetRows.clear();
        String lastCat = "";
        for (MusicApi.Playlist p : sheets) {
            if (p.category != null && !p.category.equals(lastCat)) {
                lastCat = p.category;
                sheetRows.add(p.category);
            }
            sheetRows.add(p);
        }
        sheetAdapter.notifyDataSetChanged();
    }

    private void loadSheet(final MusicApi.Playlist p) {
        setStatus("正在加载「" + p.name + "」…");
        MusicApi.loadSheet(p, (list, err) -> {
            if (list == null || list.isEmpty()) { setStatus(err == null ? "歌单为空" : err); return; }
            p.count = list.size();
            sheetAdapter.notifyDataSetChanged();
            if (service != null) {
                service.setPlaylist(new ArrayList<>(list));
                tvListName.setText("当前歌单 ▸ " + p.name + " (" + list.size() + ")");
                favoritesMode = false;
                refreshSongAdapter();
            }
            setStatus("已加载 " + list.size() + " 首，点「播放全部」开始");
            switchTab(TAB_LIST);
        });
    }

    // ===== 搜索历史 =====
    private final List<String> searchHistory = new ArrayList<>();
    private LinearLayout historyRow;

    private void loadSearchHistory() {
        searchHistory.clear();
        String raw = prefs.getString(K_SEARCH_HISTORY, null);
        if (raw != null && !raw.isEmpty()) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    String q = arr.optString(i, "");
                    if (!q.isEmpty() && !searchHistory.contains(q)) searchHistory.add(q);
                }
            } catch (Throwable ignored) {}
        }
        renderSearchHistory();
    }

    private void saveSearchKeyword(String q) {
        searchHistory.remove(q);
        searchHistory.add(0, q);
        while (searchHistory.size() > 8) searchHistory.remove(searchHistory.size() - 1);
        org.json.JSONArray arr = new org.json.JSONArray();
        for (String h : searchHistory) arr.put(h);
        prefs.edit().putString(K_SEARCH_HISTORY, arr.toString()).apply();
        renderSearchHistory();
    }

    private void renderSearchHistory() {
        if (historyRow == null) return;
        historyRow.removeAllViews();
        for (String q : searchHistory) {
            TextView chip = new TextView(this);
            chip.setText(q);
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
            chip.setTextColor(ThemeManager.textMain(this));
            chip.setBackground(ThemeManager.chip(this));
            chip.setPadding(16, 8, 16, 8);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 14, 0);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                etSearch.setText(q);
                doSearch();
            });
            TvSupport.makeFocusable(chip);   // 历史关键词可用遥控器方向键选中并直接搜索
            TvSupport.scaleItem(chip);
            historyRow.addView(chip);
        }
    }

    /** 统一搜索：本地即时出结果 + 网易云与在线聚合流式追加，全程有进度提示 */
    private void doSearch() {
        final String q = etSearch.getText().toString().trim();
        if (q.isEmpty()) { Toast.makeText(this, "请输入关键词", Toast.LENGTH_SHORT).show(); return; }
        saveSearchKeyword(q);
        searchResults.clear();
        searchAdapter.notifyDataSetChanged();
        final android.widget.TextView hint = findViewById(R.id.tvSearchHint);
        if (hint != null) hint.setText("正在搜索「" + q + "」…");

        // 1) 本地：毫秒级，立刻显示
        final java.util.List<Song> local = new java.util.ArrayList<>();
        if (service != null) {
            String lower = q.toLowerCase(Locale.ROOT);
            for (Song s : service.getPlaylist()) {
                if (s.online) continue;   // 播放队列里含在线歌，别当成本地结果重复计入
                if (s.title.toLowerCase(Locale.ROOT).contains(lower)
                        || s.artist.toLowerCase(Locale.ROOT).contains(lower)
                        || s.album.toLowerCase(Locale.ROOT).contains(lower)) local.add(s);
            }
        }
        mergeUnique(searchResults, local);
        searchAdapter.notifyDataSetChanged();
        final int[] counts = {local.size(), 0, 0}; // 本地 / 网易云 / 在线
        final java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(2);
        setStatus("本地 " + counts[0] + " 首 · 正在搜索在线…");
        if (hint != null) hint.setText("本地 " + counts[0] + " 首 · 正在搜索网易云与在线，结果陆续显示…");
        Runnable finish = () -> {
            if (pending.decrementAndGet() == 0) {
                int total = searchResults.size();
                String msg = total > 0
                        ? "共找到 " + total + " 首（去重后；本地 " + counts[0] + " · 网易云 " + counts[1]
                          + " · 在线源 " + counts[2] + " 首）"
                        : "没有找到相关歌曲，换个关键词试试";
                setStatus(msg);
                if (hint != null) hint.setText(msg);
            }
        };

        // 2) 网易云官方搜索（无损优先，通常 0.2~1s）
        NeteaseApi.search(q, (list, err) -> {
            int added = mergeUnique(searchResults, list);
            counts[1] = added;
            if (added > 0) {
                searchAdapter.notifyDataSetChanged();
                String msg = "已找到 " + searchResults.size() + " 首（本地 " + counts[0]
                        + " · 网易云 " + counts[1] + "）· 仍在搜索在线…";
                setStatus(msg);
                if (hint != null) hint.setText(msg);
            }
            finish.run();
        });

        // 3) 在线聚合主站 + 歌曲海：谁先回先显示
        MusicApi.searchStreaming(q, new MusicApi.StreamListCallback() {
            @Override public void onChunk(java.util.List<Song> chunk) {
                if (chunk == null || chunk.isEmpty()) return;
                // 「在线」统计按在线源实际返回条数计（否则与网易云重名的会被去重吞成 0，看着像在线搜不到）
                counts[2] += chunk.size();
                int added = mergeUnique(searchResults, chunk);
                if (added > 0) {
                    searchAdapter.notifyDataSetChanged();
                    String msg = "已找到 " + searchResults.size() + " 首 · 正在补全其它音源…";
                    setStatus(msg);
                    if (hint != null) hint.setText(msg);
                }
            }
            @Override public void onDone(String error) {
                String msg = searchResults.size() > 0
                        ? "共找到 " + searchResults.size() + " 首（去重后；本地 " + counts[0]
                          + " · 网易云 " + counts[1] + " · 在线源 " + counts[2] + " 首）"
                        : (error != null ? error : "没有找到相关歌曲");
                setStatus(msg);
                if (hint != null) hint.setText(msg);
                finish.run();
            }
        });
    }

    /** 按歌名+歌手去重追加，返回新增条数 */
    private static int mergeUnique(java.util.List<Song> dst, java.util.List<Song> src) {
        if (src == null || src.isEmpty()) return 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Song s : dst) seen.add(songDedupKey(s));
        int added = 0;
        for (Song s : src) {
            if (seen.add(songDedupKey(s))) { dst.add(s); added++; }
        }
        return added;
    }

    private static String songDedupKey(Song s) {
        String t = s.title == null ? "" : s.title.toLowerCase(Locale.ROOT).replaceAll("\\s", "");
        String a = s.artist == null ? "" : s.artist.toLowerCase(Locale.ROOT).replaceAll("\\s", "");
        return t + "|" + a;
    }

    /** 列表来源角标：本地 / 网易云 / 主站 / 歌曲海 */
    private static String sourceTag(Song s) {
        if (s == null) return "";
        if (!s.online) return "[本地]";
        if (s.provider == Song.PROVIDER_NETEASE) return "[网易云]";
        if (s.provider == Song.PROVIDER_GEQUHAI) return "[歌曲海]";
        return "[主站]";
    }

    // ===== 歌曲列表适配器（网站样式） =====
    private class SongAdapter extends BaseAdapter {
        private final List<Song> data;
        SongAdapter(List<Song> data) { this.data = data; }
        void clear() { data.clear(); }
        void addAll(List<Song> l) { data.addAll(l); }
        @Override public int getCount() { return data.size(); }
        @Override public Object getItem(int i) { return data.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View cv, ViewGroup parent) {
            View v = cv;
            if (v == null) v = LayoutInflater.from(PlayerActivity.this).inflate(R.layout.item_song, parent, false);
            Song s = data.get(i);
            ((TextView) v.findViewById(R.id.songIndex)).setText(String.valueOf(i + 1));
            ((TextView) v.findViewById(R.id.songArtist)).setText(
                    s.artist + (s.album == null || s.album.isEmpty() ? "" : " - " + s.album));
            ((TextView) v.findViewById(R.id.songDur)).setText(s.duration > 0 ? fmt((int) s.duration) : "");
            boolean cur = service != null && service.currentSong() != null
                    && service.currentSong().cacheKey().equals(s.cacheKey());
            TextView title = v.findViewById(R.id.songTitle);
            // 歌名旁标出播放源，方便定位哪个音源出问题
            String tag = sourceTag(s);
            SpannableString ts = new SpannableString(s.title + (tag.isEmpty() ? "" : "  " + tag));
            if (!tag.isEmpty()) {
                int start = s.title.length() + 2;
                ts.setSpan(new AbsoluteSizeSpan(11, true), start, ts.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ts.setSpan(new ForegroundColorSpan(ThemeManager.accent(PlayerActivity.this)),
                        start, ts.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            title.setText(ts);
            title.setTextColor(cur ? ThemeManager.accent(PlayerActivity.this)
                    : ThemeManager.textMain(PlayerActivity.this));
            title.setTypeface(null, cur ? Typeface.BOLD : Typeface.NORMAL);
            // 喜爱标记
            TextView fav = v.findViewById(R.id.songFav);
            fav.setText(isFavorite(s) ? "♥" : "");
            fav.setTextColor(ThemeManager.heart(PlayerActivity.this));
            ((TextView) v.findViewById(R.id.songArtist))
                    .setTextColor(ThemeManager.textSub(PlayerActivity.this));
            ((TextView) v.findViewById(R.id.songDur))
                    .setTextColor(ThemeManager.textSub(PlayerActivity.this));
            ((TextView) v.findViewById(R.id.songIndex))
                    .setTextColor(ThemeManager.textSub(PlayerActivity.this));
            TvSupport.scaleItem(v);   // 电视远距离观看：列表项文字放大
            return v;
        }
    }

    // ===== 播放回调 =====
    @Override public void onProgress(int pos, int dur) {
        if (!seeking) {
            seekBar.setMax(dur > 0 ? dur : 100);
            seekBar.setProgress(pos);
        }
        tvCur.setText(fmt(pos));
        tvDur.setText(fmt(dur));
        syncLyric(pos);
    }

    @Override public void onStateChanged(boolean playing, int index) {
        btnPlay.setText(playing ? "⏸" : "▶");
        if (vinylView != null) vinylView.setSpinning(playing && vinylOn);
        if (service != null) {
            Song s = service.currentSong();
            if (s != null && !s.cacheKey().equals(lyricCacheKey)) updateSongUI(s);
            else if (s != null) updateDownloadButton(s);
        }
        refreshStatus();
        if (currentTab == TAB_LIST) refreshSongAdapter();
    }

    @Override public void onCompletion() { /* 服务处理切歌 */ }

    @Override public void onStatus(String text) {
        if (text == null || text.isEmpty()) return;
        lyricStatus.setText(text);
        statusUntil = System.currentTimeMillis() + 2500;
    }

    /** 通知栏红心改动了收藏：重新读取并刷新界面（爱心按钮/列表红心/喜爱页） */
    @Override public void onFavoritesChanged() {
        loadFavorites();
        runOnUiThread(() -> {
            updateFavoriteButton();
            if (songAdapter != null) songAdapter.notifyDataSetChanged();
            if (searchAdapter != null) searchAdapter.notifyDataSetChanged();
        });
    }

    /** 服务探测到当前实播解码规格：状态行改为显示真实规格，不虚标 */
    @Override public void onAudioSpec(AudioSpec spec) {
        currentSpec = spec;
        runOnUiThread(this::refreshStatus);
    }

    private void setStatus(String text) {
        lyricStatus.setText(text);
        statusUntil = System.currentTimeMillis() + 2500;
    }

    private void refreshStatus() {
        // 联网解析直链期间保持显示加载提示，不要 2.5 秒后被常规状态行盖掉
        if (service != null && service.isResolving()) {
            lyricStatus.setText("正在获取在线播放地址…");
            return;
        }
        if (System.currentTimeMillis() < statusUntil || service == null) return;
        Song s = service.currentSong();
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(service.getPlaylist().size()).append(" 首");
        sb.append(" · ").append(service.getOrderName());
        // 诚实音质：优先显示 MediaExtractor 实测的解码规格；未测出时只标来源，不冒充实测无损
        if (currentSpec != null) {
            sb.append(" · ").append(currentSpec.line);
        } else if (s != null && s.online) {
            if (s.usingLocalCopy) sb.append(" · 本地");
            else if (s.provider == Song.PROVIDER_NETEASE && s.qualityTag != null && !s.qualityTag.isEmpty())
                sb.append(" · 网易云 ").append(s.qualityTag).append("(标注)");
            else sb.append(" · 在线");
        }
        if (!lyricSource.isEmpty()) sb.append(" · ").append(lyricSource);
        lyricStatus.setText(sb.toString());
        updateOrderButton();
    }

    // ===== SeekBar =====
    @Override public void onStartTrackingTouch(SeekBar s) { seeking = true; }
    @Override public void onStopTrackingTouch(SeekBar s) {
        seeking = false;
        if (service != null) service.seekTo(s.getProgress());
    }
    @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
        if (fromUser) tvCur.setText(fmt(p));
    }

    // ===== 更多设置 =====
    private void showMoreDialog() {
        if (service == null) return;
        final String[] items = {
                "音效设置：EQ / 响度均衡",
                "音质详情：" + (currentSpec != null ? currentSpec.line : "未实测"),
                "黑胶唱片：" + (vinylOn ? "开" : "关"),
                "播放模式：" + service.getOrderName(),
                "睡眠定时",
                "歌词慢 0.5 秒",
                "歌词快 0.5 秒",
                "歌词时间归零",
                "切换主题：" + ThemeManager.NAMES[ThemeManager.get(this)],
                "夜间模式：" + (night ? "开" : "关"),
                "查看大封面",
                "重新扫描本地歌曲",
                "清除已下载缓存",
                "手动选音源解析"
        };
        new AlertDialog.Builder(this)
                .setTitle("更多功能")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0: showEqDialog(); break;
                        case 1: showQualityDialog(); break;
                        case 2:
                            vinylOn = !vinylOn;
                            prefs.edit().putBoolean("vinyl_on", vinylOn).apply();
                            if (vinylView != null) {
                                vinylView.setVisibility(vinylOn ? View.VISIBLE : View.GONE);
                                vinylView.setSpinning(vinylOn && service.isPlaying());
                                if (vinylOn) loadCoverForCurrentVinyl();
                            }
                            showMoreDialog();
                            break;
                        case 3: service.cycleOrder(); refreshStatus(); break;
                        case 4: showSleepTimerDialog(); break;
                        case 5: shiftLyricOffset(-500); break;
                        case 6: shiftLyricOffset(500); break;
                        case 7: shiftLyricOffset(0); break;
                        case 8: showThemeDialog(); break;
                        case 9:
                            night = !night;
                            if (night && ThemeManager.get(this) == ThemeManager.SODA) {
                                // 汽水黑本身就是深色动态主题，开启夜间模式时先切回经典蓝
                                ThemeManager.set(this, 0);
                                Toast.makeText(this, "已切到经典蓝 + 夜间模式", Toast.LENGTH_SHORT).show();
                            }
                            prefs.edit().putBoolean("night_mode", night).apply();
                            applyNight();
                            break;
                        case 10: showBigCover(); break;
                        case 11: doScan(); break;
                        case 12: clearCache(); break;
                        case 13: showSourceRouteDialog(); break;
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 单曲手动选音源解析：试听或失效时可一键换线路（只对当前歌生效，下一首恢复自动） */
    private void showSourceRouteDialog() {
        Song s = service != null ? service.currentSong() : null;
        if (s == null || !s.online) {
            Toast.makeText(this, "本地歌曲无需在线解析", Toast.LENGTH_SHORT).show();
            return;
        }
        final int[] routes = {
                MusicApi.ROUTE_AUTO, MusicApi.ROUTE_OFFICIAL, MusicApi.ROUTE_LOSSLESS,
                MusicApi.ROUTE_MAIN, MusicApi.ROUTE_BACKUP
        };
        final String[] labels = {
                "自动选择（推荐）· 最快且自动避开试听",
                "网易云官方 320K · 最快约 0.1 秒",
                "网易云无损 FLAC 优先 · 慢但音质最好",
                "聚合主站 yinyueku · 备用线路",
                "歌曲海备用 · 最后一重兜底"
        };
        new AlertDialog.Builder(this)
                .setTitle("当前歌曲解析线路：" + s.title)
                .setItems(labels, (d, which) -> {
                    service.setPendingRoute(routes[which]);
                    Toast.makeText(this, "已切换：" + MusicApi.routeName(routes[which]) + "，正在重新加载…",
                            Toast.LENGTH_SHORT).show();
                    service.replayCurrent();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 打开黑胶时，把当前歌的封面补上（本地歌从媒体库/内嵌读，在线歌复用封面缓存） */
    private void loadCoverForCurrentVinyl() {
        Song s = service != null ? service.currentSong() : null;
        if (s == null || vinylView == null) return;
        if (s.online) {
            if (s.picUrl != null && !s.picUrl.isEmpty()) loadImageInto(cover, s.picUrl);
            else MusicApi.resolvePic(s, (url, err) -> { if (url != null) loadImageInto(cover, url); });
        } else {
            final long albumId = s.albumId;
            final String path = s.path;
            imagePool.execute(() -> {
                Bitmap bm = null;
                try {
                    Uri artUri = android.content.ContentUris.withAppendedId(
                            Uri.parse("content://media/external/audio/albumart"), albumId);
                    bm = MediaStore.Images.Media.getBitmap(getContentResolver(), artUri);
                } catch (Throwable ignored) {}
                if (bm == null) bm = EmbeddedArt.read(path);
                final Bitmap result = bm;
                handler.post(() -> { if (result != null && vinylView != null) vinylView.setCover(result); });
            });
        }
    }

    /** 音效面板：EQ 预设 + 分段滑杆 + 响度均衡开关，全部系统原生 audiofx */
    private void showEqDialog() {
        if (service == null) return;
        if (!service.isFxSupported()) {
            Toast.makeText(this, "当前设备不支持音效引擎", Toast.LENGTH_SHORT).show();
            return;
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(8));
        int main = ThemeManager.textMain(this);

        // 预设
        TextView presetTitle = new TextView(this);
        presetTitle.setText("音效预设");
        presetTitle.setTextSize(15);
        presetTitle.setTextColor(main);
        box.addView(presetTitle);
        final String[] presets = {"关闭", "流行", "摇滚", "古典", "电子", "人声"};
        new AlertDialog.Builder(this).setTitle("音效预设").setItems(presets, (pd, w) -> {
            service.applyEqPreset(w);
            showEqDialog();
        });
        Button presetBtn = new Button(this);
        presetBtn.setText("选择预设 ▾");
        presetBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("音效预设").setItems(presets, (pd, w) -> {
                    service.applyEqPreset(w);
                    showEqDialog();
                }).setNegativeButton("取消", null).show());
        box.addView(presetBtn);

        // EQ 总开关
        final CheckBox eqSwitch = new CheckBox(this);
        eqSwitch.setText("启用 10 段均衡器");
        eqSwitch.setChecked(service.isEqOn());
        eqSwitch.setTextColor(main);
        eqSwitch.setOnCheckedChangeListener((b, on) -> service.setEqEnabled(on));
        box.addView(eqSwitch);

        // 分段滑杆
        int[] range = service.getEqLevelRange();
        int bands = service.getEqBandCount();
        for (int i = 0; i < bands; i++) {
            final int idx = i;
            TextView lb = new TextView(this);
            int freq = service.getEqBandFreq(i);
            String hz = freq >= 1000 ? (freq / 1000f) + " kHz" : freq + " Hz";
            lb.setText(hz);
            lb.setTextColor(main);
            lb.setTextSize(13);
            box.addView(lb);
            SeekBar sb = new SeekBar(this);
            sb.setMax(range[1] - range[0]);
            sb.setProgress(service.getEqBandLevel(i) - range[0]);
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                    if (fromUser) service.setEqBand(idx, p + range[0]);
                }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) {}
            });
            box.addView(sb);
        }

        // 响度均衡
        View div = new View(this);
        div.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1));
        div.setBackgroundColor(0x33FFFFFF);
        box.addView(div);
        final CheckBox loudSwitch = new CheckBox(this);
        loudSwitch.setText("响度均衡（各首歌音量一致）");
        loudSwitch.setChecked(service.isLoudOn());
        loudSwitch.setTextColor(main);
        loudSwitch.setOnCheckedChangeListener((b, on) -> service.setLoudEnabled(on));
        box.addView(loudSwitch);
        TextView loudLb = new TextView(this);
        loudLb.setText("响度增益");
        loudLb.setTextColor(main);
        box.addView(loudLb);
        SeekBar loudSb = new SeekBar(this);
        loudSb.setMax(2000);
        loudSb.setProgress(service.getLoudGain());
        loudSb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) service.setLoudGain(p);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        box.addView(loudSb);
        scroll.addView(box);
        new AlertDialog.Builder(this).setTitle("音效设置")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .show();
    }

    /** 诚实音质档位：按实播解码规格高亮已达档位，未达/未测的一律置灰 */
    private void showQualityDialog() {
        Song s = service != null ? service.currentSong() : null;
        AudioSpec spec = service != null ? service.getCurrentSpec() : currentSpec;
        StringBuilder msg = new StringBuilder();
        if (spec != null) {
            msg.append("实播规格：").append(spec.line)
               .append("\n档位：").append(AudioSpec.tierName(spec.tier))
               .append("\n\n无损FLAC  ").append(spec.tier >= 2 ? "✓ 已达成" : "— 置灰")
               .append("\n高清320K  ").append(spec.tier >= 1 ? "✓ 已达成" : "— 置灰")
               .append("\n标准128K  ").append(spec.tier >= 0 ? "✓ 已达成" : "— 置灰");
            if (s != null && s.online && s.qualityTag != null && !s.qualityTag.isEmpty()) {
                int claimed = (s.qualityTag.contains("FLAC") || s.qualityTag.contains("无损")) ? 2
                        : s.qualityTag.contains("320") ? 1 : 0;
                if (claimed > spec.tier) {
                    msg.append("\n\n来源标注 ").append(s.qualityTag)
                       .append("，实播仅 ").append(AudioSpec.tierName(spec.tier))
                       .append("，已按实播判定。");
                }
            }
        } else {
            msg.append("当前音源未读到真实解码规格。\n\n");
            if (s != null && s.online && s.qualityTag != null && !s.qualityTag.isEmpty())
                msg.append("来源标注：").append(s.qualityTag).append("（未实测）\n\n");
            msg.append("无损FLAC  — 置灰\n高清320K  — 置灰\n标准128K  — 置灰");
        }
        msg.append("\n\n按实播解码规格判定，不虚标音质。");
        if (service != null) msg.append("\n当前解析线路：").append(service.getLastRoute());
        new AlertDialog.Builder(this)
                .setTitle("音质详情")
                .setMessage(msg.toString())
                .setPositiveButton("知道了", null)
                .show();
    }

    private void showSleepTimerDialog() {
        final int[] minutes = {0, 15, 30, 60};
        String[] labels = {"关闭定时", "15 分钟后暂停", "30 分钟后暂停", "60 分钟后暂停"};
        new AlertDialog.Builder(this)
                .setTitle("睡眠定时")
                .setItems(labels, (d, which) -> service.setSleepTimer(minutes[which]))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showThemeDialog() {
        final int cur = ThemeManager.get(this);
        new AlertDialog.Builder(this)
                .setTitle("选择主题配色")
                .setSingleChoiceItems(ThemeManager.NAMES, cur, (d, which) -> {
                    ThemeManager.set(this, which);
                    // 选了彩色/汽水黑主题时自动关掉夜间模式，避免黑底盖住配色
                    if (night && which != 0) {
                        night = false;
                        prefs.edit().putBoolean("night_mode", false).apply();
                    }
                    if (which == ThemeManager.SODA) {
                        Song s = service != null ? service.currentSong() : null;
                        if (s == null) ThemeManager.setCoverPalette(null, null, false);
                        else applyCoverPalette(lastCoverBitmap);
                    }
                    applyNight();
                    d.dismiss();
                    Toast.makeText(this, "已切换：" + ThemeManager.NAMES[which], Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void clearCache() {
        long bytes = AudioCache.cachedSize(this);
        String size = bytes >= 1024 * 1024
                ? (bytes / 1024 / 1024) + " MB" : (bytes / 1024) + " KB";
        new AlertDialog.Builder(this)
                .setTitle("清除已下载缓存")
                .setMessage("当前缓存占用 " + size + "。\n清除后在线歌将重新联网播放。")
                .setPositiveButton("清除", (d, w) -> {
                    java.io.File dir = getExternalFilesDir("music_cache");
                    if (dir != null && dir.exists()) {
                        java.io.File[] fs = dir.listFiles();
                        if (fs != null) for (java.io.File f : fs) f.delete();
                    }
                    for (Song f : favorites) f.cachePath = null;
                    saveFavorites();
                    if (service != null) {
                        for (Song p : service.getPlaylist()) p.cachePath = null;
                    }
                    Song cur = service != null ? service.currentSong() : null;
                    if (cur != null) updateDownloadButton(cur);
                    Toast.makeText(this, "缓存已清除", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void shiftLyricOffset(int delta) {
        if (delta == 0) lyricOffsetMs = 0;
        else lyricOffsetMs += delta;
        prefs.edit().putInt("lyric_offset_ms", lyricOffsetMs).apply();
        lastLyricLine = -2;
        lastLyricBucket = -1;
        setStatus("歌词时间偏移：" + (lyricOffsetMs >= 0 ? "+" : "") + lyricOffsetMs + "ms");
        if (service != null) syncLyric(service.getPosition());
    }

    private void applyNight() {
        if (root == null) return;
        ThemeManager.setNight(night);
        ThemeManager.apply(this, root);
        getWindow().setStatusBarColor(ThemeManager.statusBar(this));
        // 下载按钮在浅色主题下需要用强调色着色（绿勾保留原色）
        updateDownloadButton(service != null ? service.currentSong() : null);
        // 列表项颜色随主题变化
        if (songAdapter != null) songAdapter.notifyDataSetChanged();
        if (searchAdapter != null) searchAdapter.notifyDataSetChanged();
        renderSearchHistory();
        // 强制歌词用新配色重绘
        lastLyricLine = -2;
        lastLyricBucket = -1;
        if (service != null) syncLyric(service.getPosition());
        // 重设 tab（含搜索图标 tint）随主题变色
        if (tabLabels[0] != null) switchTab(currentTab);
    }

    // ===== 歌曲切换 → UI + 歌词 + 封面 =====
    private void updateSongUI(Song s) {
        String key = s.cacheKey();
        boolean changed = !key.equals(lyricCacheKey);
        tvTitle.setText(s.title);
        if (miniSong != null) miniSong.setText(s.title + " - " + (s.artist == null ? "" : s.artist));
        String album = s.album == null ? "" : s.album.trim();
        tvArtist.setText(album.isEmpty() || album.equals("未知专辑")
                ? s.artist : s.artist + " · " + album);
        loadCover(s);
        if (vinylView != null) vinylView.setCover(null);
        updateFavoriteButton();
        updateDownloadButton(s);
        if (changed) loadLyric(s);
    }

    private void loadCover(Song s) {
        if (s.online) {
            if (s.picUrl != null && !s.picUrl.isEmpty()) {
                loadImageInto(cover, s.picUrl);
            } else {
                cover.setImageResource(R.drawable.cover_placeholder);
                MusicApi.resolvePic(s, (url, err) -> {
                    if (url != null) { s.picUrl = url; loadImageInto(cover, url); }
                });
            }
            return;
        }
        // 先放占位图，再异步取真实封面（媒体库 → 文件内嵌）
        cover.setImageResource(R.drawable.cover_placeholder);
        final long albumId = s.albumId;
        final String songPath = s.path;
        imagePool.execute(() -> {
            Bitmap bm = null;
            try {
                Uri artUri = android.content.ContentUris.withAppendedId(
                        Uri.parse("content://media/external/audio/albumart"), albumId);
                bm = MediaStore.Images.Media.getBitmap(getContentResolver(), artUri);
            } catch (Throwable ignored) {}
            if (bm == null) bm = EmbeddedArt.read(songPath);
            final Bitmap result = bm;
            handler.post(() -> {
                if (result != null) {
                    cover.setImageBitmap(result);
                    if (vinylView != null) vinylView.setCover(result);
                    lastCoverBitmap = result;
                    applyCoverPalette(result);
                } else {
                    lastCoverBitmap = null;
                    applyCoverPalette(null);
                }
            });
        });
    }

    /** 汽水黑：按当前封面提取 9 级色阶与模糊氛围图，并即时刷新整屏配色 */
    private void applyCoverPalette(Bitmap bm) {
        if (ThemeManager.get(this) != ThemeManager.SODA || night) return;
        if (bm == null) {
            ThemeManager.setCoverPalette(null, null, true);
            applyNight();
            return;
        }
        CoverPalette.Result r = CoverPalette.from(bm);
        if (r == null) return;
        ThemeManager.setCoverPalette(r.base, r.blurred, true);
        applyNight();
    }

    private void showBigCover() {
        if (service == null || service.currentSong() == null) {
            Toast.makeText(this, "还没有歌曲", Toast.LENGTH_SHORT).show(); return;
        }
        Song s = service.currentSong();
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setAdjustViewBounds(true);
        iv.setImageResource(R.drawable.cover_placeholder);
        new AlertDialog.Builder(this).setTitle(s.title).setView(iv)
                .setPositiveButton("关闭", null).show();
        if (s.online) {
            if (s.picUrl != null && !s.picUrl.isEmpty()) loadImageInto(iv, s.picUrl);
            else MusicApi.resolvePic(s, (url, err) -> { if (url != null) loadImageInto(iv, url); });
        } else {
            final long albumId = s.albumId;
            final String songPath = s.path;
            imagePool.execute(() -> {
                Bitmap bm = null;
                try {
                    Uri artUri = android.content.ContentUris.withAppendedId(
                            Uri.parse("content://media/external/audio/albumart"), albumId);
                    bm = MediaStore.Images.Media.getBitmap(getContentResolver(), artUri);
                } catch (Throwable ignored) {}
                if (bm == null) bm = EmbeddedArt.read(songPath);
                final Bitmap result = bm;
                handler.post(() -> { if (result != null) iv.setImageBitmap(result); });
            });
        }
    }

    private void loadImageInto(final ImageView iv, final String url) {
        if (url == null || url.isEmpty()) { iv.setImageResource(R.drawable.cover_placeholder); return; }
        Bitmap cached = coverCache.get(url);
        if (cached != null) {
            iv.setImageBitmap(cached);
            if (vinylOn && vinylView != null) vinylView.setCover(cached);
            lastCoverBitmap = cached;
            applyCoverPalette(cached);
            return;
        }
        imagePool.execute(() -> {
            Bitmap bm = null;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
                conn.setRequestProperty("Referer", "https://www.yinyueku.cn/");
                InputStream in = conn.getInputStream();
                bm = BitmapFactory.decodeStream(in);
                in.close();
                if (bm != null) coverCache.put(url, bm);
            } catch (Throwable e) { Log.w(TAG, "load image failed", e); }
            finally { if (conn != null) conn.disconnect(); }
            final Bitmap result = bm;
            handler.post(() -> {
                if (result != null) {
                    iv.setImageBitmap(result);
                    if (vinylOn && vinylView != null) vinylView.setCover(result);
                    lastCoverBitmap = result;
                    applyCoverPalette(result);
                } else {
                    iv.setImageResource(R.drawable.cover_placeholder);
                    lastCoverBitmap = null;
                    applyCoverPalette(null);
                }
            });
        });
    }

    // ===== 歌词：本地缓存 / 同名文件 / 联网匹配 =====
    private void loadLyric(Song s) {
        lyricCacheKey = s.cacheKey();
        lastLyricLine = -2;
        lastLyricBucket = -1;
        currentLrc = null;

        // lrc_v2：升级缓存版本，让旧的错误匹配缓存全部作废
        String cached = prefs.getString(LRC_KEY_PREFIX + lyricCacheKey, null);
        if (cached != null && !cached.isEmpty()) {
            applyLrc(Lrc.parse(cached), "本地缓存"); return;
        }
        String sidecar = readSidecarLrc(s.path);
        if (sidecar != null) {
            applyLrc(Lrc.parse(sidecar), "本地歌词");
            prefs.edit().putString(LRC_KEY_PREFIX + lyricCacheKey, sidecar).apply();
            return;
        }

        setStatus("正在匹配歌词…");
        if (s.online) {
            MusicApi.resolveLyric(s, (lrc, err) -> {
                if (lrc == null) { applyLrc(null, "暂无歌词"); return; }
                applyLrc(lrc, "在线歌词");
                prefs.edit().putString(LRC_KEY_PREFIX + lyricCacheKey, lrcToRaw(lrc)).apply();
            });
        } else {
            LyricApi.match(s, (lrc, mt, ma) -> {
                if (lrc == null) { applyLrc(null, "暂无歌词"); return; }
                applyLrc(lrc, mt != null ? "已匹配：" + mt + " - " + ma : "已匹配");
                prefs.edit().putString(LRC_KEY_PREFIX + lyricCacheKey, lrcToRaw(lrc)).apply();
            });
        }
    }

    private void applyLrc(Lrc lrc, String status) {
        currentLrc = lrc;
        lyricSource = status == null ? "" : status;
        lastLyricLine = -2;
        lastLyricBucket = -1;
        if (lrc == null || lrc.isEmpty()) {
            lyricView.setText("暂时没有歌词\n点右上角图标 → 手动匹配试试");
            refreshStatus();
            return;
        }
        syncLyric(service != null ? service.getPosition() : 0);
    }

    /** 逐行 + 逐字高亮 */
    private void syncLyric(int curMs) {
        if (currentLrc == null || currentLrc.isEmpty()) return;
        int cur = Math.max(0, curMs + lyricOffsetMs);
        List<Lrc.Line> lines = currentLrc.getLines();
        int idx = currentLrc.indexAt(cur);
        int bucket = 0;
        int lit = 0;
        if (idx >= 0 && idx < lines.size()) {
            long start = lines.get(idx).timeMs;
            long end = idx + 1 < lines.size() ? lines.get(idx + 1).timeMs : start + 4000;
            if (end <= start) end = start + 4000;
            double p = Math.max(0, Math.min(1, (double) (cur - start) / (end - start)));
            bucket = (int) (p * 10);   // 10 档足够顺滑，比 20 档少一半重绘
            lit = (int) (lines.get(idx).text.length() * (bucket / 10f));
        }
        if (idx == lastLyricLine && bucket == lastLyricBucket) return;
        int lyricMain = ThemeManager.textMain(this);
        int lyricAccent = ThemeManager.accent(this);
        if (idx != lastLyricLine) {
            // 换句：重建整段文本并滚动定位（约每 4 秒一次）
            lastLyricLine = idx;
            lastLyricBucket = bucket;
            rebuildLyricText(lines, idx, lit, lyricMain, lyricAccent);
        } else {
            // 同句：只改新点亮/熄灭的那几个字的颜色，不 setText、不触发 TextView 重排
            lastLyricBucket = bucket;
            updateLitChars(lit, lyricMain, lyricAccent);
        }
    }

    /** 换句时重建整段歌词 Spannable，并缓存当前句逐字 Span 供增量更新 */
    private void rebuildLyricText(List<Lrc.Line> lines, int idx, int lit, int lyricMain, int lyricAccent) {
        StringBuilder sb = new StringBuilder();
        List<int[]> spans = new ArrayList<>();
        List<Integer> lineOffsets = new ArrayList<>();
        int charStart = -1;
        int charCount = 0;
        for (int i = 0; i < lines.size(); i++) {
            Lrc.Line ln = lines.get(i);
            lineOffsets.add(sb.length());
            if (i == idx) {
                int st = sb.length();
                String text = ln.text;
                charStart = st;
                charCount = text.length();
                for (int j = 0; j < charCount; j++) {
                    sb.append(text.charAt(j));
                    spans.add(new int[]{st + j, st + j + 1, j < lit ? 0 : 3});
                }
                if (ln.translation != null && !ln.translation.isEmpty()) {
                    int ts = sb.length();
                    sb.append("\n").append(ln.translation);
                    spans.add(new int[]{ts, sb.length(), 2});
                }
            } else {
                int st = sb.length();
                sb.append(ln.text);
                if (ln.translation != null && !ln.translation.isEmpty()) sb.append("\n").append(ln.translation);
                spans.add(new int[]{st, sb.length(), 1});
            }
            sb.append("\n");
        }

        int lyricSub = ThemeManager.textSub(this);
        SpannableString ss = new SpannableString(sb.toString());
        ss.setSpan(new ForegroundColorSpan(lyricSub), 0, sb.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        // 当前句整行先高亮放大，再叠逐字进度色，避免"唱的那句和其他行一个颜色看不见"
        if (idx >= 0 && idx < lineOffsets.size()) {
            int st = lineOffsets.get(idx);
            int enAll = idx + 1 < lineOffsets.size() ? lineOffsets.get(idx + 1) : sb.length();
            if (enAll > st) {
                ss.setSpan(new ForegroundColorSpan(lyricMain), st, enAll, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ss.setSpan(new StyleSpan(Typeface.BOLD), st, enAll, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ss.setSpan(new AbsoluteSizeSpan(22, true), st, enAll, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        litSpans = charCount > 0 ? new ForegroundColorSpan[charCount] : null;
        litStarts = charCount > 0 ? new int[charCount] : null;
        for (int[] sp : spans) {
            // 0=当前句已唱(强调色) 3=当前句未唱(主色) 2=当前句翻译(强调色) 1=其他行(淡色)
            int color = sp[2] == 1 ? lyricSub : (sp[2] == 3 ? lyricMain : lyricAccent);
            ForegroundColorSpan f = new ForegroundColorSpan(color);
            ss.setSpan(f, sp[0], sp[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (charStart >= 0 && sp[0] >= charStart && sp[0] - charStart < charCount
                    && (sp[2] == 0 || sp[2] == 3)) {
                int j = sp[0] - charStart;
                litSpans[j] = f;
                litStarts[j] = sp[0];
            }
        }
        cachedLyricText = ss;
        litShown = lit;
        final int finalIdx = idx;
        lyricView.setText(ss);
        if (idx >= 0) {
            // 用实际行高计算，带翻译的行占两行；post 等布局完成后再滚，避免 getHeight 为 0
            int linesBefore = 0;
            for (int i = 0; i < idx; i++) {
                linesBefore += 1 + (lines.get(i).translation != null && !lines.get(i).translation.isEmpty() ? 1 : 0);
            }
            final int linesBeforeFinal = linesBefore;
            lyricView.post(() -> {
                if (finalIdx != lastLyricLine) return;   // 期间已切到别的行，不覆盖新滚动
                int lineH = lyricView.getLineHeight();
                if (lineH <= 0) lineH = dp(24);
                int target = (int) (linesBeforeFinal * lineH - lyricView.getHeight() / 3f + lineH / 2f);
                lyricView.scrollTo(0, Math.max(0, target));
            });
        }
    }

    /** 同句内只替换变化字的颜色 Span，避免整段歌词重建与重排 */
    private void updateLitChars(int newLit, int lyricMain, int lyricAccent) {
        if (cachedLyricText == null || litSpans == null) return;
        int from = Math.max(0, Math.min(litShown, newLit));
        int to = Math.min(litSpans.length, Math.max(litShown, newLit));
        for (int j = from; j < to; j++) {
            ForegroundColorSpan old = litSpans[j];
            if (old == null) continue;
            cachedLyricText.removeSpan(old);
            ForegroundColorSpan f = new ForegroundColorSpan(j < newLit ? lyricAccent : lyricMain);
            cachedLyricText.setSpan(f, litStarts[j], litStarts[j] + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            litSpans[j] = f;
        }
        litShown = newLit;
        lyricView.invalidate();
    }

    // ===== 手动匹配 =====
    private void showManualMatch() {
        if (service == null) return;
        Song s = service.currentSong();
        final EditText et = new EditText(this);
        et.setHint("输入歌名或 歌名 歌手");
        et.setText(s != null ? s.title : "");
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("手动搜索歌词")
                .setView(et)
                .setPositiveButton("搜索", (d, w) -> {
                    String q = et.getText().toString().trim();
                    if (q.isEmpty()) return;
                    setStatus("正在搜索歌词…");
                    if (s != null && s.online) {
                        MusicApi.search(q, (list, err) -> {
                            if (list == null || list.isEmpty()) { Toast.makeText(this, "没找到歌词", Toast.LENGTH_SHORT).show(); return; }
                            MusicApi.resolveLyric(list.get(0), (lrc, e) -> {
                                applyLrc(lrc, lrc == null ? "没找到歌词" : "手动匹配");
                                if (lrc != null) prefs.edit().putString(LRC_KEY_PREFIX + lyricCacheKey, lrcToRaw(lrc)).apply();
                            });
                        });
                    } else {
                        LyricApi.matchByQuery(q, (lrc, mt, ma) -> {
                            applyLrc(lrc, lrc == null ? "没找到歌词" : "手动匹配：" + mt + " - " + ma);
                            if (lrc != null) prefs.edit().putString(LRC_KEY_PREFIX + lyricCacheKey, lrcToRaw(lrc)).apply();
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ===== 工具 =====
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private String lrcToRaw(Lrc lrc) {
        StringBuilder sb = new StringBuilder();
        // 先写全部原文行
        for (Lrc.Line ln : lrc.getLines()) {
            sb.append(lrcTime(ln.timeMs)).append(ln.text).append("\n");
        }
        // 再写翻译行（带 <<译>> 前缀），parse 时原文已就位可正确挂载
        for (Lrc.Line ln : lrc.getLines()) {
            if (ln.translation != null && !ln.translation.isEmpty()) {
                sb.append(lrcTime(ln.timeMs)).append(Lrc.TRANS_PREFIX).append(ln.translation).append("\n");
            }
        }
        return sb.toString();
    }

    private String lrcTime(long ms) {
        long m = ms / 60000;
        long sec = (ms % 60000) / 1000;
        long cs = (ms % 1000) / 10;
        return String.format(Locale.ROOT, "[%02d:%02d.%02d]", m, sec, cs);
    }

    private String readSidecarLrc(String path) {
        try {
            if (path == null || !path.contains(".")) return null;
            String base = path.substring(0, path.lastIndexOf('.'));
            String[] cands = {base + ".lrc", base.substring(base.lastIndexOf('/') + 1) + ".lrc"};
            for (String c : cands) {
                File f = new File(c);
                if (f.exists()) {
                    FileInputStream in = new FileInputStream(f);
                    byte[] b = new byte[(int) f.length()];
                    in.read(b); in.close();
                    return new String(b, "UTF-8");
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private String fmt(int ms) {
        if (ms < 0) ms = 0;
        int s = ms / 1000;
        return (s / 60) + ":" + String.format(Locale.ROOT, "%02d", s % 60);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (service != null) onProgress(service.getPosition(), service.getDuration());
            refreshStatus();
            handler.postDelayed(this, 300);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        handler.post(tick);
        if (service != null) {
            Song s = service.currentSong();
            if (s != null) updateSongUI(s);
        }
    }

    @Override protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
        if (service != null) service.savePosition();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(tick);
        try { unbindService(conn); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
