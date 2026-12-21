package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.tvshell.iptvnator.Prefs;
import org.tvshell.iptvnator.ShellApp;
import org.tvshell.iptvnator.backend.HttpFetcher;
import org.tvshell.iptvnator.backend.LiveClient;
import org.tvshell.iptvnator.backend.LiveTv;
import org.tvshell.iptvnator.backend.ProviderException;
import org.tvshell.iptvnator.server.TvShellServer;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Live TV as a real Android screen (Fire TV app, opt-in in Settings): categories on the left, channels in
 * the middle with what is on now and next, a small live picture and the programme details on the right.
 * Lists are plain recycling ListViews, so scrolling does not depend on the web view.
 *
 * <p>The login comes from the page (the web backend remembers it, see LiveTv.lastAccount), the guide from
 * the guide file the app already reads. OK opens the channel full screen in the built-in player; channel
 * up/down there comes back here and moves on.
 */
public class NativeLiveActivity extends Activity {

    private static final int BG = 0xFF0B1220;
    private static final int PANEL = 0xFF111B2E;
    private static final int ACCENT = 0xFF7CC4FF;
    private static final int TEXT = 0xFFF5F5F7;
    private static final int DIM = 0xFF9AA7BD;
    private static final int KIND_SEARCH = 0, KIND_ALL = 1, KIND_CATEGORY = 2, KIND_EPG = 4, KIND_FAV = 5, KIND_EDIT = 6;
    private static final long TEN_MINUTES_MS = 10 * 60 * 1000L;
    private static final int GUIDE_BATCH = 600;
    private static final long PREVIEW_DWELL_MS = 700;

    private static final class Entry {
        final int kind;
        final String label;
        final LiveTv.Category category;

        Entry(int kind, String label, LiveTv.Category category) {
            this.kind = kind;
            this.label = label;
            this.category = category;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(3);
    private final LiveClient client = new LiveClient(new HttpFetcher());
    private ClockText clock;

    private LiveTv.Account account;
    private List<String> servers = new ArrayList<String>();
    private final List<Entry> entries = new ArrayList<Entry>();
    private List<LiveTv.Channel> all = new ArrayList<LiveTv.Channel>();
    /** Every category the server lists, the ones the owner hid, the favorite channels (saved per login). */
    private List<LiveTv.Category> allCats = new ArrayList<LiveTv.Category>();
    private java.util.Set<String> hidden = new java.util.HashSet<String>();
    private java.util.Set<String> favs = new java.util.HashSet<String>();
    private String acctKey = "";
    private List<LiveTv.Channel> shown = new ArrayList<LiveTv.Channel>();
    private final Map<String, LiveTv.NowNext> nowNext = new HashMap<String, LiveTv.NowNext>();
    private int activeEntry = 1;
    /** Just opened: no channels are listed until a category is picked (OK on it). */
    private boolean awaitingPick;
    /** The details strip with the small picture (the grid pane's top); hidden together with the grid while nothing is picked. */
    private View topStrip;
    private String searchText = "";
    private boolean destroyed;
    private boolean failed;
    private int guideTries;
    private int fullScreenIndex = -1;
    /** The channel playing full screen now, and the one before it (holding Back in the player switches between them). */
    private LiveTv.Channel nowPlaying;
    private LiveTv.Channel lastPlayed;
    private long lastSwapAt;
    private Prefs prefs;
    /** True: the time grid (satellite-guide style); false: the simple channel list (Settings switch). */
    private boolean gridMode;
    private boolean onlyEpg;
    /** True: OK starts the corner picture, OK again on the same channel goes full screen; false: the picture starts by itself. */
    private boolean previewOnOk;
    /** Grid: the category list slides away once a category is picked, Back brings it back (Settings switch). */
    private boolean hideCategoriesOnPick;
    private boolean categoriesHidden;
    private int categoriesWidth;
    /** The channel the corner picture is showing ("" when none). */
    private String previewId = "";
    /** The channel the corner picture is showing now (it can be a different one from the highlighted row). */
    private LiveTv.Channel previewChannel;
    private GuideGridView grid;
    /** The channels the picked entry offers (before "Only with EPG"); {@code shown} is what the screen lists. */
    private List<LiveTv.Channel> scope = new ArrayList<LiveTv.Channel>();
    private final Map<String, List<LiveTv.Programme>> schedules = new HashMap<String, List<LiveTv.Programme>>();
    private final Map<String, Long> fetchedAt = new HashMap<String, Long>();
    private final Set<String> covered = new HashSet<String>();
    private final Set<String> logoBusy = new HashSet<String>();
    private boolean guideRead;
    /** The provider's own schedule per channel (asked for rows the guide file does not carry far enough ahead), and when it was asked. */
    private final java.util.concurrent.ConcurrentHashMap<String, List<LiveTv.Programme>> providerSched =
        new java.util.concurrent.ConcurrentHashMap<String, List<LiveTv.Programme>>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> providerAt =
        new java.util.concurrent.ConcurrentHashMap<String, Long>();
    private static final long PROVIDER_RECHECK_MS = 30L * 60_000L;
    // What the guide holds, shown in a small line under the hint (a troubleshooting aid; see updateDiag).
    private TextView diagView;
    private LiveTv.Channel diagChannel;
    private String lastSecondLine = "";
    private volatile Map<String, Object> guideInfo;
    private volatile int provOk;
    private volatile int provEmpty;
    private volatile int provFail;
    private volatile String provLastError = "";
    private static final int PROVIDER_ASKS_PER_PASS = 12;
    private final ExecutorService providerPool = Executors.newFixedThreadPool(3);
    // Background scan of the picked category: channels with no information are asked of the provider, nearest the selection first.
    private final ExecutorService scanPool = Executors.newFixedThreadPool(2);
    private volatile int scanGen;
    private boolean scanning;
    private static final int SCAN_CHUNK = 30;
    private boolean loadingRows;
    private boolean loadAgain;
    private boolean coverageBusy;
    private boolean sparseBusy;
    private int rowsFirst;
    private int rowsLast;
    private long allLoadedAt;
    private long sparseAt;
    private long coverageAt;
    private String lastSelectedId = "";
    private int allIndex = 1;

    private FrameLayout root;
    private ListView categoryList;
    private ListView channelList;
    private FrameLayout slot;
    private TextView status;
    private TextView infoName;
    private TextView infoNow;
    private TextView infoNext;
    private TextView infoDesc;
    private ProgressBar infoBar;
    private CategoryAdapter categoryAdapter;
    private ChannelAdapter channelAdapter;
    private PreviewPlayer preview;
    private LruCache<String, Bitmap> logos;

    private final Runnable previewRun = new Runnable() {
        @Override public void run() {
            startPreview();
        }
    };
    private final Runnable guideRun = new Runnable() {
        @Override public void run() {
            refreshGuide();
        }
    };

    // ------------------------------------------------------------------ lifecycle
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        gridMode = prefs.nativeLiveGrid();
        onlyEpg = prefs.liveOnlyEpg();
        previewOnOk = prefs.livePreviewOnOk();
        hideCategoriesOnPick = prefs.liveHideCategories();
        clock = new ClockText(prefs.liveClock12());
        account = LiveTv.lastAccount();
        if (account == null) {
            // Nothing has asked the provider yet (the page has not been used): nothing to show.
            finish();
            return;
        }
        acctKey = account.server + "|" + account.username;
        hidden = prefs.liveHidden(acctKey);
        favs = prefs.liveFavorites(acctKey);
        servers.add(account.server);
        for (String s : ServerPair.servers()) if (!servers.contains(s)) servers.add(s);
        logos = new LruCache<String, Bitmap>(8 * 1024) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        buildScreen();
        setContentView(root);
        preview = new PreviewPlayer(this, root, null); // no close button on the TV screen (the phone app has one)
        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (account == null || root == null) return;
        hideSystemUi();
        int zap = NativePlayerActivity.takeZap();
        boolean wantLast = NativePlayerActivity.takeLast();
        if (wantLast && lastPlayed != null && prefs.liveLastChannel()) {
            // Back held in the full-screen player: swap with the channel watched before.
            lastSwapAt = android.os.SystemClock.uptimeMillis();
            LiveTv.Channel target = lastPlayed;
            int at = shown.indexOf(target);
            if (at >= 0) moveToIndex(at);
            playFullScreen(target, at);
            return;
        }
        if (zap != 0 && fullScreenIndex >= 0 && !shown.isEmpty()) {
            // Channel up/down in the full-screen player: move on here and open the next channel.
            int next = Math.max(0, Math.min(shown.size() - 1, fullScreenIndex + zap));
            moveToIndex(next);
            openFullScreen(next);
            return;
        }
        fullScreenIndex = -1;
        if (!shown.isEmpty()) schedulePreview();
        handler.removeCallbacks(guideRun);
        handler.postDelayed(guideRun, 1000);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(previewRun);
        handler.removeCallbacks(guideRun);
        if (preview != null) preview.stop();
        previewId = "";
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        if (preview != null) preview.stop();
        worker.shutdownNow();
        providerPool.shutdownNow();
        scanPool.shutdownNow();
        super.onDestroy();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // --------------------------------------------------------------------- screen
    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(int sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private ListView list(int backgroundColor) {
        ListView l = new ListView(this);
        l.setBackgroundColor(backgroundColor);
        l.setDivider(null);
        l.setVerticalScrollBarEnabled(false);
        l.setFocusable(true);
        l.setFocusableInTouchMode(true);
        l.setItemsCanFocus(false);
        l.setChoiceMode(ListView.CHOICE_MODE_NONE);
        GradientDrawable selector = new GradientDrawable();
        selector.setColor(0x4D7CC4FF);
        selector.setStroke(dp(2), ACCENT);
        selector.setCornerRadius(dp(8));
        l.setSelector(selector);
        return l;
    }

    private void buildScreen() {
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.HORIZONTAL);

        categoryList = list(PANEL);
        categoryAdapter = new CategoryAdapter();
        categoryList.setAdapter(categoryAdapter);
        categoriesWidth = dp(gridMode ? 220 : 240);
        content.addView(categoryList, new LinearLayout.LayoutParams(categoriesWidth, ViewGroup.LayoutParams.MATCH_PARENT));

        status = text(18, DIM, false);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(24), dp(24), dp(24), dp(24));
        status.setText("Loading channels…");

        if (gridMode) buildGridPane(content);
        else buildListPane(content);

        root.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        categoryList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (awaitingPick) return; // nothing is listed until OK on a category
                Entry e = entries.get(position);
                // Not again for the row that is already showing (re-laying out the list reports it as selected once more).
                if ((e.kind == KIND_ALL || e.kind == KIND_CATEGORY || e.kind == KIND_FAV) && !(position == activeEntry && searchText.isEmpty())) chooseEntry(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        categoryList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                Entry e = entries.get(position);
                if (e.kind == KIND_SEARCH) askSearch();
                else if (e.kind == KIND_EPG) {
                    toggleOnlyEpg();
                } else if (e.kind == KIND_EDIT) {
                    askCategories();
                } else {
                    chooseEntry(position);
                    focusResults();
                    hideCategories();
                }
            }
        });
        if (!gridMode) {
            channelList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    showInfo(position);
                    schedulePreview();
                }
                @Override public void onNothingSelected(AdapterView<?> parent) { }
            });
            channelList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    onOk(position);
                }
            });
            channelList.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
                @Override public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                    toggleFavorite(channelAt(position));
                    return true;
                }
            });
        }
    }

    /** The simple version: a channel list in the middle, the picture and details on the right. */
    private void buildListPane(LinearLayout content) {
        FrameLayout middle = new FrameLayout(this);
        channelList = list(BG);
        channelAdapter = new ChannelAdapter();
        channelList.setAdapter(channelAdapter);
        middle.addView(channelList, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        middle.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(middle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackgroundColor(PANEL);
        right.setPadding(dp(16), dp(16), dp(16), dp(16));
        slot = new FrameLayout(this);
        slot.setBackgroundColor(0xFF000000);
        right.addView(slot, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(196)));
        infoName = text(20, TEXT, true);
        infoName.setPadding(0, dp(14), 0, dp(6));
        infoName.setMaxLines(2);
        right.addView(infoName);
        infoNow = text(16, TEXT, false);
        infoNow.setMaxLines(2);
        right.addView(infoNow);
        infoBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        infoBar.setMax(1000);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        barParams.topMargin = dp(6);
        barParams.bottomMargin = dp(8);
        right.addView(infoBar, barParams);
        infoNext = text(15, DIM, false);
        infoNext.setMaxLines(2);
        right.addView(infoNext);
        infoDesc = text(14, DIM, false);
        infoDesc.setPadding(0, dp(10), 0, 0);
        infoDesc.setMaxLines(7);
        right.addView(infoDesc);
        TextView hint = text(12, DIM, false);
        hint.setPadding(0, dp(12), 0, 0);
        hint.setText(previewOnOk ? "OK: picture   •   OK again: full screen   •   Play/Pause: picture full screen   •   Menu: search   •   Back: close" : "OK: full screen   •   Menu: search   •   Back: close");
        right.addView(hint);
        content.addView(right, new LinearLayout.LayoutParams(dp(380), ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** The satellite-guide version: the picture and details on top, the time grid below. */
    private void buildGridPane(LinearLayout content) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setBackgroundColor(PANEL);
        top.setPadding(dp(16), dp(10), dp(16), dp(10));
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        infoName = text(18, ACCENT, true);
        infoName.setSingleLine(true);
        infoName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(infoName);
        infoNow = text(17, TEXT, true);
        infoNow.setMaxLines(2);
        infoNow.setEllipsize(android.text.TextUtils.TruncateAt.END);
        infoNow.setPadding(0, dp(4), 0, 0);
        info.addView(infoNow);
        infoBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        infoBar.setMax(1000);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(dp(220), dp(5));
        barParams.topMargin = dp(5);
        barParams.bottomMargin = dp(5);
        info.addView(infoBar, barParams);
        infoDesc = text(13, DIM, false);
        infoDesc.setMaxLines(3);
        infoDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(infoDesc);
        infoNext = text(13, DIM, false);
        infoNext.setSingleLine(true);
        infoNext.setEllipsize(android.text.TextUtils.TruncateAt.END);
        infoNext.setPadding(0, dp(4), 0, 0);
        info.addView(infoNext);
        TextView hint = text(11, DIM, false);
        hint.setPadding(0, dp(4), 0, 0);
        hint.setText(previewOnOk ? "OK: picture   •   OK again: full screen   •   Play/Pause: picture full screen   •   Menu: search   •   Back: categories" : "OK: full screen   •   Menu: search   •   Back: categories");
        info.addView(hint);
        diagView = text(10, DIM, false);
        diagView.setMaxLines(3);
        diagView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        diagView.setPadding(0, dp(4), 0, 0);
        info.addView(diagView);
        top.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        slot = new FrameLayout(this);
        slot.setBackgroundColor(0xFF000000);
        LinearLayout.LayoutParams slotParams = new LinearLayout.LayoutParams(dp(256), dp(144));
        slotParams.leftMargin = dp(14);
        top.addView(slot, slotParams);
        topStrip = top;
        column.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(164)));

        FrameLayout frame = new FrameLayout(this);
        grid = new GuideGridView(this);
        grid.setHost(gridHost);
        frame.addView(grid, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        frame.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        column.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(column, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    }

    // ----------------------------------------------------------------------- data
    private void load() {
        failed = false;
        status.setVisibility(View.VISIBLE);
        status.setText("Loading channels…");
        if (gridMode && topStrip != null) {
            topStrip.setVisibility(View.GONE);
            grid.setVisibility(View.GONE);
        }
        worker.execute(new Runnable() {
            @Override public void run() {
                List<LiveTv.Category> cats = null;
                List<LiveTv.Channel> chans = null;
                String error = null;
                try {
                    // Read ahead behind the loading screen (LivePreload); waits for it if it is still reading.
                    LivePreload.Data ready = LivePreload.await(account, 60_000L);
                    if (ready != null && !ready.channels.isEmpty()) {
                        cats = ready.categories;
                        chans = ready.channels;
                    } else {
                        cats = client.categories(account, servers);
                        chans = client.channels(account, servers);
                    }
                } catch (ProviderException e) {
                    error = e.getMessage();
                } catch (RuntimeException e) {
                    error = String.valueOf(e.getMessage());
                }
                final List<LiveTv.Category> c = cats;
                final List<LiveTv.Channel> ch = chans;
                final String err = error;
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (destroyed) return;
                        if (err != null || c == null || ch == null) {
                            failed = true;
                            status.setVisibility(View.VISIBLE);
                            status.setText("Could not load the channels.\n" + (err == null ? "" : err + "\n") + "\nOK to try again, Back to close.");
                            focusResults();
                            return;
                        }
                        onLoaded(c, ch);
                    }
                });
            }
        });
    }

    private void onLoaded(List<LiveTv.Category> cats, List<LiveTv.Channel> chans) {
        all = chans;
        allLoadedAt = System.currentTimeMillis();
        allCats = cats;
        rebuildEntries();
        activeEntry = gridMode ? -1 : allIndex;
        categoryAdapter.notifyDataSetChanged();
        status.setVisibility(chans.isEmpty() ? View.VISIBLE : View.GONE);
        if (chans.isEmpty()) {
            // The server answered with no channels (busy, limited or a wrong login): say so and let OK ask again.
            failed = true;
            if (topStrip != null) topStrip.setVisibility(View.GONE);
            if (grid != null) grid.setVisibility(View.GONE);
            status.setVisibility(View.VISIBLE);
            status.setText("The server returned no live channels.\n\nOK to try again, Back to close.");
            focusResults();
            return;
        }
        if (gridMode) {
            // Nothing is listed until a category is picked.
            awaitingPick = true;
            scope = new ArrayList<LiveTv.Channel>();
            shown = scope;
            showResults();
        } else {
            chooseEntry(allIndex);
        }
        categoryList.setSelection(allIndex);
        focusResults();
    }

    /** Search, "Filter categories", "Only with EPG", Favorites, All channels, then the categories that are not hidden. */
    private void rebuildEntries() {
        entries.clear();
        entries.add(new Entry(KIND_SEARCH, "Search…", null));
        entries.add(new Entry(KIND_EDIT, "Filter categories…", null));
        if (gridMode) entries.add(new Entry(KIND_EPG, "", null));
        entries.add(new Entry(KIND_FAV, "\u2605 Favorites", null));
        allIndex = entries.size();
        entries.add(new Entry(KIND_ALL, "All channels", null));
        for (LiveTv.Category c : LiveTv.visibleCategories(allCats, hidden)) entries.add(new Entry(KIND_CATEGORY, c.name, c));
    }

    /** All channels, without the ones in hidden categories. */
    private List<LiveTv.Channel> visibleAll() {
        return LiveTv.withoutCategories(all, hidden);
    }

    private boolean onFavoritesEntry() {
        return activeEntry >= 0 && activeEntry < entries.size() && entries.get(activeEntry).kind == KIND_FAV;
    }

    private int indexOfEntry(int kind, String categoryId) {
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (e.kind != kind) continue;
            if (kind != KIND_CATEGORY || (e.category != null && e.category.id.equals(categoryId))) return i;
        }
        return -1;
    }

    /** The list of entries changed (a category hidden or shown): keep the open one if it is still there. */
    private void afterEntriesChanged(int kind, String categoryId) {
        categoryAdapter.notifyDataSetChanged();
        if (!searchText.isEmpty()) {
            scope = LiveTv.search(visibleAll(), searchText);
            applyScope();
            return;
        }
        int index = kind < 0 ? -1 : indexOfEntry(kind, categoryId);
        if (index >= 0) {
            chooseEntry(index);
            return;
        }
        activeEntry = -1;
        if (gridMode) {
            awaitingPick = true;
            scope = new ArrayList<LiveTv.Channel>();
            shown = scope;
            showResults();
        } else {
            chooseEntry(allIndex);
        }
    }

    /**
     * Every category with a tick for the ones that are shown, grouped by country / language prefix: OK on a group's line
     * ticks or unticks the whole group, OK on a category does that one.
     */
    private void askCategories() {
        if (allCats.isEmpty()) return;
        final List<LiveTv.CategoryGroup> groups = LiveTv.groupCategories(allCats);
        final java.util.Set<String> shownIds = new java.util.HashSet<String>();
        for (LiveTv.Category c : allCats) if (!hidden.contains(c.id)) shownIds.add(c.id);
        // Every group starts closed (short list to move through); OK on a group opens or closes it.
        final java.util.Set<String> open = new java.util.HashSet<String>();
        final List<Object> rows = new ArrayList<Object>();
        final Runnable rebuildRows = new Runnable() {
            @Override public void run() {
                rows.clear();
                for (LiveTv.CategoryGroup g : groups) {
                    rows.add(g);
                    if (open.contains(g.label)) rows.addAll(g.categories);
                }
            }
        };
        rebuildRows.run();
        final Entry cur = activeEntry >= 0 && activeEntry < entries.size() ? entries.get(activeEntry) : null;
        final ListView listView = new ListView(this);
        listView.setBackgroundColor(BG);
        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return rows.size(); }
            @Override public Object getItem(int position) { return rows.get(position); }
            @Override public long getItemId(int position) { return position; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView t = convertView instanceof TextView ? (TextView) convertView : new TextView(NativeLiveActivity.this);
                t.setTextSize(17);
                t.setSingleLine(true);
                t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                Object row = rows.get(position);
                if (row instanceof LiveTv.CategoryGroup) {
                    LiveTv.CategoryGroup g = (LiveTv.CategoryGroup) row;
                    int on = 0;
                    for (LiveTv.Category c : g.categories) if (shownIds.contains(c.id)) on++;
                    String mark = on == g.categories.size() ? "\u2611" : on == 0 ? "\u2610" : "\u25A3";
                    String arrow = open.contains(g.label) ? "\u25BE" : "\u25B8";
                    t.setText(arrow + "  " + mark + "  " + g.label + "  (" + on + "/" + g.categories.size() + ")");
                    t.setTypeface(Typeface.DEFAULT_BOLD);
                    t.setTextColor(ACCENT);
                    t.setPadding(dp(12), dp(10), dp(12), dp(10));
                } else {
                    LiveTv.Category c = (LiveTv.Category) row;
                    t.setText((shownIds.contains(c.id) ? "\u2611  " : "\u2610  ") + c.name);
                    t.setTypeface(Typeface.DEFAULT);
                    t.setTextColor(TEXT);
                    t.setPadding(dp(36), dp(8), dp(12), dp(8));
                }
                return t;
            }
        };
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                Object row = rows.get(position);
                if (row instanceof LiveTv.CategoryGroup) {
                    LiveTv.CategoryGroup g = (LiveTv.CategoryGroup) row;
                    if (!open.remove(g.label)) open.add(g.label);
                    rebuildRows.run();
                } else {
                    LiveTv.Category c = (LiveTv.Category) row;
                    if (!shownIds.remove(c.id)) shownIds.add(c.id);
                }
                adapter.notifyDataSetChanged();
            }
        });
        // The list gets a fixed height: left to itself it fills the whole window and pushes Save off the screen.
        final android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        int listHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.5f);
        box.addView(listView, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight));
        // OK held on a group ticks or unticks all of it without opening it.
        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                Object row = rows.get(position);
                if (!(row instanceof LiveTv.CategoryGroup)) return false;
                LiveTv.CategoryGroup g = (LiveTv.CategoryGroup) row;
                boolean allOn = true;
                for (LiveTv.Category c : g.categories) if (!shownIds.contains(c.id)) allOn = false;
                for (LiveTv.Category c : g.categories) {
                    if (allOn) shownIds.remove(c.id);
                    else shownIds.add(c.id);
                }
                adapter.notifyDataSetChanged();
                return true;
            }
        });
        final AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Filter categories")
            .setMessage("OK opens or closes a group. Hold OK on a group to tick or untick all of it.")
            .setView(box)
            .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    hidden.clear();
                    for (LiveTv.Category c : allCats) if (!shownIds.contains(c.id)) hidden.add(c.id);
                    prefs.setLiveHidden(acctKey, hidden);
                    rebuildEntries();
                    afterEntriesChanged(cur == null ? -1 : cur.kind, cur == null || cur.category == null ? null : cur.category.id);
                }
            })
            .setNeutralButton("Tick all", null)
            .setNegativeButton("Cancel", null)
            .create();
        dialog.show();
        // "Tick all" keeps the window open.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                for (LiveTv.Category c : allCats) shownIds.add(c.id);
                adapter.notifyDataSetChanged();
            }
        });
    }

    /** Adds the channel to the favorites or takes it out (OK held on a channel). */
    private void toggleFavorite(LiveTv.Channel c) {
        if (c == null) return;
        boolean added = favs.add(c.id);
        if (!added) favs.remove(c.id);
        prefs.setLiveFavorites(acctKey, favs);
        toast(added ? "Added to Favorites: " + c.name : "Removed from Favorites: " + c.name);
        categoryAdapter.notifyDataSetChanged();
        if (onFavoritesEntry() && !added) {
            int keep = selectedIndex();
            scope = LiveTv.favorites(all, favs);
            applyScope();
            if (!shown.isEmpty()) moveToIndex(Math.min(keep, shown.size() - 1));
        } else if (gridMode) {
            grid.invalidate();
        } else {
            channelAdapter.notifyDataSetChanged();
        }
    }

    private void chooseEntry(int position) {
        if (position < 0 || position >= entries.size()) return;
        Entry e = entries.get(position);
        activeEntry = position;
        searchText = "";
        if (e.kind == KIND_CATEGORY) scope = LiveTv.inCategory(all, e.category.id);
        else if (e.kind == KIND_FAV) scope = LiveTv.favorites(all, favs);
        else scope = visibleAll();
        applyScope();
    }

    /** What the picked entry offers, narrowed by "Only with EPG" in the grid. */
    private void applyScope() {
        scanGen++;
        awaitingPick = false;
        shown = gridMode && onlyEpg ? LiveTv.onlyWithGuide(scope, covered, guideRead) : scope;
        showResults();
    }

    private void showResults() {
        categoryAdapter.notifyDataSetChanged();
        if (gridMode) {
            lastSelectedId = "";
            grid.reset(0);
        } else {
            channelAdapter.notifyDataSetChanged();
            channelList.setSelection(0);
            showInfo(0);
        }
        status.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        // The web guide's empty state: a TV picture over "Select a category".
        status.setCompoundDrawables(null, awaitingPick ? pickIcon() : null, null, null);
        if (gridMode && topStrip != null) {
            // Nothing picked yet: no details, picture, time line or rows; only "Select a category" fills the pane.
            topStrip.setVisibility(awaitingPick ? View.GONE : View.VISIBLE);
            grid.setVisibility(awaitingPick ? View.GONE : View.VISIBLE);
        }
        status.setCompoundDrawablePadding(dp(16));
        if (shown.isEmpty()) {
            if (awaitingPick) status.setText("Select a category");
            else if (!searchText.isEmpty()) status.setText("No channel matches “" + searchText + "”.");
            else if (onFavoritesEntry()) status.setText("No favorites yet.\n\nHold OK on a channel to add it here.");
            else if (gridMode && onlyEpg && !guideRead) status.setText("Loading the guide…");
            else if (gridMode && onlyEpg) status.setText("No channel has guide information here.");
            else status.setText("No channels here.");
        }
        schedulePreview();
        guideTries = 0;
        handler.removeCallbacks(guideRun);
        handler.postDelayed(guideRun, 200);
    }

    private android.graphics.drawable.Drawable pickIcon() {
        int size = dp(84);
        android.graphics.drawable.Drawable icon = new TvIcon(0xFF50627A, dp(3));
        icon.setBounds(0, 0, size, size);
        return icon;
    }

    /** A line drawing of a television with a play triangle, like the web guide's "Select a category" picture. */
    private static final class TvIcon extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint line = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        TvIcon(int color, float stroke) {
            line.setColor(color);
            line.setStyle(android.graphics.Paint.Style.STROKE);
            line.setStrokeWidth(stroke);
            line.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            line.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            fill.setColor(color);
            fill.setStyle(android.graphics.Paint.Style.FILL);
        }

        @Override public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            float l = b.left + w * 0.08f, r = b.right - w * 0.08f, t = b.top + h * 0.26f, bt = b.bottom - h * 0.06f;
            canvas.drawRoundRect(new android.graphics.RectF(l, t, r, bt), w * 0.08f, w * 0.08f, line);
            float cx = b.left + w * 0.5f;
            canvas.drawLine(cx, t, cx - w * 0.17f, b.top + h * 0.08f, line);
            canvas.drawLine(cx, t, cx + w * 0.17f, b.top + h * 0.08f, line);
            float my = (t + bt) / 2f;
            android.graphics.Path play = new android.graphics.Path();
            play.moveTo(cx - w * 0.1f, my - h * 0.14f);
            play.lineTo(cx - w * 0.1f, my + h * 0.14f);
            play.lineTo(cx + w * 0.14f, my);
            play.close();
            canvas.drawPath(play, fill);
        }

        @Override public void setAlpha(int alpha) { line.setAlpha(alpha); fill.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { line.setColorFilter(filter); fill.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private void toggleOnlyEpg() {
        onlyEpg = !onlyEpg;
        prefs.setLiveOnlyEpg(onlyEpg);
        if (awaitingPick) {
            categoryAdapter.notifyDataSetChanged();
            return;
        }
        if (onlyEpg && !guideRead) refreshCoverage();
        applyScope();
    }

    // The results pane is the grid or the list: these keep the rest of the screen from caring which.
    private int selectedIndex() {
        return gridMode ? (grid == null ? 0 : grid.selectedRow()) : channelList.getSelectedItemPosition();
    }

    private void moveToIndex(int index) {
        if (gridMode) grid.moveBy(index - grid.selectedRow());
        else channelList.setSelection(index);
    }

    /** A category was picked: the list slides out to the left and the guide gets the whole width. */
    private void hideCategories() {
        if (!gridMode || !hideCategoriesOnPick || categoriesHidden || categoryList.getVisibility() != View.VISIBLE) return;
        categoriesHidden = true;
        grid.requestFocus(); // before the list goes away, so the focus does not jump
        categoryList.animate().cancel();
        categoryList.animate().translationX(-categoriesWidth).setDuration(180).withEndAction(new Runnable() {
            @Override public void run() {
                if (categoriesHidden) categoryList.setVisibility(View.GONE);
            }
        }).start();
    }

    /** Back: the list slides in again from the left, on the entry that is picked. */
    private void showCategories() {
        if (!categoriesHidden) return;
        categoriesHidden = false;
        categoryList.animate().cancel();
        categoryList.setTranslationX(-categoriesWidth);
        categoryList.setVisibility(View.VISIBLE);
        categoryList.animate().translationX(0).setDuration(180).start();
        categoryList.setSelection(activeEntry);
        categoryList.requestFocus();
    }

    private void focusResults() {
        if (gridMode) grid.requestFocus();
        else channelList.requestFocus();
    }

    private void askSearch() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine(true);
        input.setText(searchText);
        new AlertDialog.Builder(this)
            .setTitle("Search channels")
            .setView(input)
            .setPositiveButton("Search", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) {
                    String q = input.getText().toString().trim();
                    if (q.isEmpty()) return;
                    searchText = q;
                    scope = LiveTv.search(visibleAll(), q);
                    applyScope();
                    focusResults();
                    hideCategories();
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void refreshGuide() {
        if (gridMode) gridTick();
        else refreshListGuide();
    }

    /** Asks the guide file for what is on now and next on the channels shown (the first batch), and again soon. */
    private void refreshListGuide() {
        if (destroyed || shown.isEmpty()) return;
        TvShellServer server = ShellApp.currentServer();
        if (server == null) return;
        final List<LiveTv.Channel> batch = new ArrayList<LiveTv.Channel>(shown.subList(0, Math.min(shown.size(), GUIDE_BATCH)));
        final TvShellServer backendOwner = server;
        worker.execute(new Runnable() {
            @Override public void run() {
                List<String> ids = new ArrayList<String>();
                List<String> names = new ArrayList<String>();
                for (LiveTv.Channel c : batch) {
                    if (!c.epgId.isEmpty() && !ids.contains(c.epgId)) ids.add(c.epgId);
                    names.add(c.name);
                }
                Map<String, Object> answer;
                try {
                    answer = backendOwner.backend().liveGuide(account, ids, names);
                } catch (RuntimeException e) {
                    return;
                }
                final Map<String, LiveTv.NowNext> result = LiveTv.nowNext(batch, answer, System.currentTimeMillis() / 1000);
                final boolean ready = answer != null && "ready".equals(String.valueOf(answer.get("state")));
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (destroyed) return;
                        nowNext.putAll(result);
                        channelAdapter.notifyDataSetChanged();
                        showInfo(selectedIndex());
                        guideTries++;
                        handler.removeCallbacks(guideRun);
                        // Still reading the guide file: look again soon; once it is ready, refresh every minute.
                        if (!ready && guideTries < 30) handler.postDelayed(guideRun, 6000);
                        else if (ready) handler.postDelayed(guideRun, 60000);
                    }
                });
            }
        });
    }

    // --------------------------------------------------------------------- details
    private LiveTv.Channel channelAt(int position) {
        return position >= 0 && position < shown.size() ? shown.get(position) : null;
    }

    private String timeRange(LiveTv.Programme p) {
        return clock.range(p.startSec, p.stopSec);
    }

    private void showInfo(int position) {
        LiveTv.Channel c = channelAt(position);
        if (c == null) {
            infoName.setText("");
            infoNow.setText("");
            infoNext.setText("");
            infoDesc.setText("");
            infoBar.setProgress(0);
            return;
        }
        infoName.setText(c.number + "  " + c.name);
        LiveTv.NowNext nn = nowNext.get(c.id);
        long now = System.currentTimeMillis() / 1000;
        if (nn != null && nn.now != null) {
            infoNow.setText(nn.now.title + "\n" + timeRange(nn.now));
            infoBar.setProgress((int) (nn.now.progress(now) * 1000));
            infoDesc.setText(nn.now.description);
        } else {
            infoNow.setText("No channel information");
            infoBar.setProgress(0);
            infoDesc.setText("");
        }
        infoNext.setText(nn != null && nn.next != null ? "Next: " + nn.next.title + "  " + timeRange(nn.next) : "");
    }

    // ---------------------------------------------------------------------- playing
    private String streamFor(LiveTv.Channel c) {
        String server = client.workingServer();
        if (server == null) server = account.server;
        return LiveTv.streamUrl(server, account.username, account.password, c.id);
    }

    private void schedulePreview() {
        handler.removeCallbacks(previewRun);
        // Picture on OK: moving around starts nothing (a picture that is already playing stays until OK is pressed on another channel).
        if (previewOnOk) return;
        if (channelAt(selectedIndex()) == null) {
            if (preview != null) preview.stop();
            return;
        }
        handler.postDelayed(previewRun, PREVIEW_DWELL_MS);
    }

    private void startPreview() {
        startPreviewFor(channelAt(selectedIndex()));
    }

    private void startPreviewFor(LiveTv.Channel c) {
        if (destroyed || preview == null) return;
        if (c == null || slot.getWidth() < 16) return;
        int[] at = new int[2];
        slot.getLocationInWindow(at);
        previewId = c.id;
        previewChannel = c;
        preview.start(streamFor(c), at[0], at[1], slot.getWidth(), slot.getHeight());
        if (gridMode && grid != null) gridSelected(selectedIndex(), grid.selectedProgramme());
    }

    /** OK on a channel: the first OK shows it in the corner, OK again on that channel opens it full screen. */
    private void onOk(int position) {
        LiveTv.Channel c = channelAt(position);
        if (c == null) return;
        if (!previewOnOk || c.id.equals(previewId)) {
            openFullScreen(position);
            return;
        }
        startPreviewFor(c);
    }

    /**
     * Play/Pause on the remote: the corner picture goes full screen, whichever row is highlighted now,
     * so browsing on and then deciding to watch what was in the picture needs no searching for it again.
     * Does nothing when no picture is showing.
     */
    private boolean openPreviewFullScreen() {
        LiveTv.Channel c = previewChannel;
        if (c == null || previewId.isEmpty() || preview == null || !preview.isShowing()) return false;
        int position = -1;
        for (int i = 0; i < shown.size(); i++) {
            if (c.id.equals(shown.get(i).id)) {
                position = i;
                break;
            }
        }
        handler.removeCallbacks(previewRun);
        preview.stop();
        previewId = "";
        playFullScreen(c, position);
        return true;
    }

    private void openFullScreen(int position) {
        LiveTv.Channel c = channelAt(position);
        if (c == null) return;
        handler.removeCallbacks(previewRun);
        if (preview != null) preview.stop();
        previewId = "";
        playFullScreen(c, position);
    }

    /** Opens the full-screen player on {@code c} and remembers it, and the channel it replaces, for the Back hold. */
    private void playFullScreen(LiveTv.Channel c, int position) {
        if (nowPlaying != null && !nowPlaying.id.equals(c.id)) lastPlayed = nowPlaying;
        nowPlaying = c;
        fullScreenIndex = position;
        android.content.Intent intent = NativePlayerActivity.intent(this, streamFor(c), c.name);
        if (lastPlayed != null && prefs.liveLastChannel()) intent = NativePlayerActivity.withLastChannel(intent);
        startActivity(intent);
    }

    // ------------------------------------------------------------------------ keys
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            askSearch();
            return true;
        }
        if ((keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY)
                && event.getRepeatCount() == 0 && openPreviewFullScreen()) {
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) {
            if (!shown.isEmpty()) {
                int step = keyCode == KeyEvent.KEYCODE_CHANNEL_UP ? -1 : 1;
                int next = Math.max(0, Math.min(shown.size() - 1, selectedIndex() + step));
                moveToIndex(next);
            }
            return true;
        }
        if (failed && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
            load();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // --------------------------------------------------------------------- adapters
    private final class CategoryAdapter extends BaseAdapter {
        @Override public int getCount() { return entries.size(); }
        @Override public Object getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            TextView t = convertView instanceof TextView ? (TextView) convertView : null;
            if (t == null) {
                t = text(17, TEXT, false);
                t.setPadding(dp(18), dp(12), dp(12), dp(12));
                t.setSingleLine(true);
                t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                t.setLayoutParams(new AbsListViewParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
            }
            Entry e = entries.get(position);
            boolean active = position == activeEntry;
            t.setText(e.kind == KIND_EPG ? "Only with EPG: " + (onlyEpg ? "on" : "off") : e.kind == KIND_FAV ? "\u2605 Favorites" + (favs.isEmpty() ? "" : " (" + favs.size() + ")") : (position == 0 && !searchText.isEmpty() ? "Search…" : e.label));
            t.setTextColor(active ? ACCENT : (e.kind == KIND_SEARCH || e.kind == KIND_EPG || e.kind == KIND_EDIT ? DIM : TEXT));
            t.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            return t;
        }
    }

    private static final class AbsListViewParams extends android.widget.AbsListView.LayoutParams {
        AbsListViewParams(int w, int h) {
            super(w, h);
        }
    }

    private static final class Row {
        TextView number;
        ImageView logo;
        TextView name;
        TextView now;
        ProgressBar bar;
    }

    private final class ChannelAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row;
            View view = convertView;
            if (view == null) {
                LinearLayout line = new LinearLayout(NativeLiveActivity.this);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setGravity(Gravity.CENTER_VERTICAL);
                line.setPadding(dp(12), dp(6), dp(12), dp(6));
                line.setLayoutParams(new AbsListViewParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72)));
                row = new Row();
                row.number = text(15, DIM, false);
                row.number.setGravity(Gravity.CENTER);
                line.addView(row.number, new LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT));
                row.logo = new ImageView(NativeLiveActivity.this);
                row.logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
                LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(dp(56), dp(56));
                logoParams.leftMargin = dp(6);
                logoParams.rightMargin = dp(12);
                line.addView(row.logo, logoParams);
                LinearLayout col = new LinearLayout(NativeLiveActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                row.name = text(17, TEXT, true);
                row.name.setSingleLine(true);
                row.name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                col.addView(row.name);
                row.now = text(14, DIM, false);
                row.now.setSingleLine(true);
                row.now.setEllipsize(android.text.TextUtils.TruncateAt.END);
                col.addView(row.now);
                row.bar = new ProgressBar(NativeLiveActivity.this, null, android.R.attr.progressBarStyleHorizontal);
                row.bar.setMax(1000);
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
                bp.topMargin = dp(4);
                col.addView(row.bar, bp);
                line.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                line.setTag(row);
                view = line;
            } else {
                row = (Row) view.getTag();
            }
            LiveTv.Channel c = shown.get(position);
            row.number.setText(String.valueOf(c.number));
            row.name.setText((favs.contains(c.id) ? "\u2605 " : "") + c.name);
            LiveTv.NowNext nn = nowNext.get(c.id);
            if (nn != null && nn.now != null) {
                row.now.setText(nn.now.title);
                row.bar.setVisibility(View.VISIBLE);
                row.bar.setProgress((int) (nn.now.progress(System.currentTimeMillis() / 1000) * 1000));
            } else {
                row.now.setText(nn != null && nn.next != null ? "Next: " + nn.next.title : "No channel information");
                row.bar.setVisibility(View.INVISIBLE);
            }
            showLogo(row.logo, c.icon);
            return view;
        }
    }

    // ------------------------------------------------------------------- the grid's data
    private final GuideGridView.Host gridHost = new GuideGridView.Host() {
        @Override public int rowCount() { return shown.size(); }
        @Override public LiveTv.Channel channel(int row) { return channelAt(row); }
        @Override public List<LiveTv.Programme> programmes(LiveTv.Channel channel) { return schedules.get(channel.id); }
        @Override public Bitmap logo(LiveTv.Channel channel) { return gridLogo(channel.icon); }
        @Override public void onSelected(int row, LiveTv.Programme programme) { gridSelected(row, programme); }
        @Override public void onOpen(int row) { onOk(row); }
        @Override public void onFavorite(int row) { toggleFavorite(channelAt(row)); }
        @Override public boolean isFavorite(LiveTv.Channel channel) { return favs.contains(channel.id); }
        @Override public void onRowsShown(int first, int last) { loadRows(first, last); }
    };

    /** The selection moved: the details on top follow, and the picture follows once the channel (not just the block) changed. */
    private void gridSelected(int row, LiveTv.Programme p) {
        LiveTv.Channel c = channelAt(row);
        if (c == null) {
            infoName.setText("");
            infoNow.setText("");
            infoDesc.setText("");
            infoNext.setText("");
            infoBar.setProgress(0);
            return;
        }
        infoName.setText(c.number + "  " + c.name);
        long now = System.currentTimeMillis() / 1000;
        if (p != null) {
            infoNow.setText(p.title);
            boolean airing = p.startSec <= now && now < p.stopSec;
            infoBar.setProgress(airing ? (int) (p.progress(now) * 1000) : 0);
            infoDesc.setText(timeRange(p) + (airing ? "  •  on now" : "") + (p.description.isEmpty() ? "" : "\n" + p.description));
            LiveTv.Programme next = null;
            List<LiveTv.Programme> list = schedules.get(c.id);
            if (list != null) {
                int at = list.indexOf(p);
                if (at >= 0 && at + 1 < list.size()) next = list.get(at + 1);
            }
            infoNext.setText(next == null ? "" : "Next: " + next.title + "  " + timeRange(next));
        } else {
            infoNow.setText("No channel information");
            infoBar.setProgress(0);
            infoDesc.setText("");
            infoNext.setText("");
        }
        diagChannel = c;
        updateDiag();
        if (!c.id.equals(lastSelectedId)) {
            lastSelectedId = c.id;
            schedulePreview();
        }
    }

    /**
     * One small line about the guide, for finding out why a row is empty: the state of the guide file (size, whether
     * it was cut short by the size cap, how far ahead it reaches), what the selected channel has and from where, and
     * how the per-channel asks to the provider went. Remove once the guide is settled.
     */
    private void updateDiag() {
        if (diagView == null || !gridMode) return;
        StringBuilder t = new StringBuilder("Guide: ");
        Map<String, Object> g = guideInfo;
        final ClockText hm = clock;
        if (g == null) {
            t.append("not asked yet");
        } else {
            t.append(String.valueOf(g.get("state")));
            if (g.get("channelCount") != null) t.append(", ").append(g.get("channelCount")).append(" ch, ").append(g.get("programmes")).append(" prog");
            if (Boolean.TRUE.equals(g.get("truncated"))) t.append(", CUT SHORT");
            if (g.get("ageMs") instanceof Number) t.append(", ").append(((Number) g.get("ageMs")).longValue() / 60000L).append(" min old, ").append(Boolean.TRUE.equals(g.get("fromDisk")) ? "saved copy" : "downloaded this run");
            Object end = g.get("typicalEndMs");
            if (end instanceof Number && ((Number) end).longValue() > 0) t.append(", file to ").append(hm.at(((Number) end).longValue() / 1000L));
            Object entries = g.get("entries");
            if (entries instanceof Number && ((Number) entries).intValue() > 0) {
                t.append("; file has ").append(entries).append(" entries, readable ").append(g.get("seen")).append(", first start \"").append(g.get("sampleStart")).append("\"");
            }
            Object seen = g.get("seen");
            if (seen instanceof Number && ((Number) seen).intValue() > 0) {
                java.text.SimpleDateFormat full = new java.text.SimpleDateFormat("dd HH:mm", java.util.Locale.US);
                t.append("; whole file ").append(seen).append(" prog, ")
                    .append(full.format(new java.util.Date(((Number) g.get("seenFirstStart")).longValue()))).append(" to ")
                    .append(full.format(new java.util.Date(((Number) g.get("seenLastStop")).longValue())));
            }
            if (g.get("error") != null) t.append(", ").append(g.get("error"));
        }
        StringBuilder second = new StringBuilder();
        LiveTv.Channel c = diagChannel;
        if (c != null) {
            List<LiveTv.Programme> have = schedules.get(c.id);
            second.append("Row: ");
            if (have == null || have.isEmpty()) second.append("nothing");
            else second.append(have.size()).append(" prog to ").append(hm.at(LiveTv.endsAt(have)))
                .append(providerSched.containsKey(c.id) ? " (provider)" : " (file)");
            second.append("   ");
        }
        second.append("Provider asks: ").append(provOk).append(" ok, ").append(provEmpty).append(" empty, ").append(provFail).append(" failed");
        if (provFail > 0) second.append(" (").append(provLastError).append(")");
        diagView.setText(t.toString());
        // The second line goes where a programme description would be: it is empty for a channel with no information.
        if (infoDesc != null) {
            String now = infoDesc.getText().toString();
            if (now.length() == 0 || now.equals(lastSecondLine)) infoDesc.setText(second.toString());
            lastSecondLine = second.toString();
        }
    }

    /** Loads the programmes of the rows on screen and a few around them (the latest request wins; one read at a time). */
    private void loadRows(int first, int last) {
        rowsFirst = first;
        rowsLast = last;
        if (loadingRows) {
            loadAgain = true;
            return;
        }
        startLoadRows();
    }

    private void startLoadRows() {
        TvShellServer server = ShellApp.currentServer();
        if (destroyed || server == null) return;
        long nowMs = System.currentTimeMillis();
        final List<LiveTv.Channel> batch = new ArrayList<LiveTv.Channel>();
        // The guide file is in memory, so a wide stretch of rows is read from it at once (the whole category fills together);
        // only the rows near the screen are asked of the provider.
        for (int i = Math.max(0, rowsFirst - 100); i <= rowsLast + 400 && i < shown.size(); i++) {
            LiveTv.Channel c = shown.get(i);
            Long at = fetchedAt.get(c.id);
            if (at == null || nowMs - at.longValue() > TEN_MINUTES_MS) batch.add(c);
        }
        if (batch.isEmpty()) return;
        final java.util.Set<String> visibleIds = new java.util.HashSet<String>();
        for (int i = Math.max(0, rowsFirst); i <= rowsLast && i < shown.size(); i++) visibleIds.add(shown.get(i).id);
        final java.util.Set<String> nearIds = new java.util.HashSet<String>();
        for (int i = Math.max(0, rowsFirst - 4); i <= rowsLast + 8 && i < shown.size(); i++) nearIds.add(shown.get(i).id);
        loadingRows = true;
        final TvShellServer owner = server;
        worker.execute(new Runnable() {
            @Override public void run() {
                List<String> ids = new ArrayList<String>();
                List<String> names = new ArrayList<String>();
                for (LiveTv.Channel c : batch) {
                    if (!c.epgId.isEmpty() && !ids.contains(c.epgId)) ids.add(c.epgId);
                    names.add(c.name);
                }
                Map<String, Object> answer = null;
                try {
                    answer = owner.backend().liveGuide(account, ids, names);
                } catch (RuntimeException ignored) {
                    answer = null;
                }
                if (answer != null) guideInfo = answer;
                final Map<String, List<LiveTv.Programme>> got = LiveTv.schedules(batch, answer);
                final boolean ready = answer != null && "ready".equals(String.valueOf(answer.get("state")));
                // Like the web guide: a channel whose guide-file schedule stops short (or is missing) is also asked for
                // its own schedule from the provider, and whichever reaches further ahead is shown. Three at a time, the
                // rows on screen first, each row drawn as soon as its answer is in (a provider can take many seconds each).
                final java.util.Set<String> unasked = new java.util.HashSet<String>();
                if (ready) {
                    final long nowMs2 = System.currentTimeMillis();
                    long needEnd = nowMs2 / 1000 + 10L * 3600L;
                    final List<LiveTv.Channel> todo = new ArrayList<LiveTv.Channel>();
                    for (int pass = 0; pass < 2; pass++) {
                        for (LiveTv.Channel c : batch) {
                            if (visibleIds.contains(c.id) != (pass == 0)) continue;
                            if (!nearIds.contains(c.id)) continue;
                            List<LiveTv.Programme> have = LiveTv.longer(got.get(c.id), providerSched.get(c.id));
                            if (have != null && !have.isEmpty()) got.put(c.id, have);
                            if (LiveTv.endsAt(have) >= needEnd) continue;
                            Long at = providerAt.get(c.id);
                            if (at != null && nowMs2 - at.longValue() < PROVIDER_RECHECK_MS) continue;
                            if (todo.size() >= PROVIDER_ASKS_PER_PASS) unasked.add(c.id);
                            else todo.add(c);
                        }
                    }
                    java.util.concurrent.ExecutorCompletionService<Object[]> done =
                        new java.util.concurrent.ExecutorCompletionService<Object[]>(providerPool);
                    for (final LiveTv.Channel c : todo) {
                        providerAt.put(c.id, Long.valueOf(nowMs2));
                        done.submit(new java.util.concurrent.Callable<Object[]>() {
                            @Override public Object[] call() {
                                try {
                                    return new Object[] {c, client.fullEpg(account, servers, c.id), null};
                                } catch (Exception e) {
                                    return new Object[] {c, null, String.valueOf(e.getMessage())};
                                }
                            }
                        });
                    }
                    for (int i = 0; i < todo.size() && !destroyed; i++) {
                        try {
                            Object[] r = done.take().get();
                            final LiveTv.Channel c = (LiveTv.Channel) r[0];
                            @SuppressWarnings("unchecked") final List<LiveTv.Programme> own = (List<LiveTv.Programme>) r[1];
                            if (r[2] != null) {
                                provFail++;
                                provLastError = (String) r[2];
                            } else if (own == null || own.isEmpty()) {
                                provEmpty++;
                            } else {
                                provOk++;
                                providerSched.put(c.id, own);
                                got.put(c.id, LiveTv.longer(got.get(c.id), own));
                                handler.post(new Runnable() {
                                    @Override public void run() {
                                        if (destroyed) return;
                                        schedules.put(c.id, LiveTv.longer(schedules.get(c.id), own));
                                        grid.dataChanged();
                                        updateDiag();
                                    }
                                });
                            }
                        } catch (Exception e) {
                            provFail++;
                            provLastError = String.valueOf(e.getMessage());
                        }
                    }
                }
                handler.post(new Runnable() {
                    @Override public void run() {
                        loadingRows = false;
                        if (destroyed) return;
                        if (schedules.size() > 6000) {
                            schedules.clear();
                            fetchedAt.clear();
                            providerSched.clear();
                        }
                        schedules.putAll(got);
                        // Only a read of the finished guide file counts as an answer; before that the rows are asked again soon.
                        if (ready) {
                            Long stamp = Long.valueOf(System.currentTimeMillis());
                            long needEnd2 = System.currentTimeMillis() / 1000 + 10L * 3600L;
                            for (LiveTv.Channel c : batch) {
                                if (unasked.contains(c.id)) continue;
                                // A far row whose file schedule is short has not had its provider ask yet: read it again when it gets near.
                                if (!nearIds.contains(c.id) && !providerAt.containsKey(c.id) && LiveTv.endsAt(got.get(c.id)) < needEnd2) continue;
                                fetchedAt.put(c.id, stamp);
                            }
                        }
                        grid.dataChanged();
                        updateDiag();
                        if (loadAgain || !unasked.isEmpty()) {
                            // Rows still waiting for their own schedule come round again at once.
                            loadAgain = false;
                            startLoadRows();
                        } else {
                            startScan();
                        }
                    }
                });
            }
        });
    }

    /**
     * Like the web guide's background scan: once the rows on screen are in, the channels of this category that have no
     * information at all are checked against the guide file and then asked of the provider (two at a time, the ones nearest
     * the selection first), each row drawn as its answer arrives. Stops when the category changes.
     */
    private void startScan() {
        if (destroyed || scanning || !gridMode || shown.isEmpty()) return;
        Map<String, Object> g = guideInfo;
        if (g == null || !"ready".equals(String.valueOf(g.get("state")))) return;
        final TvShellServer owner = ShellApp.currentServer();
        if (owner == null) return;
        final int gen = scanGen;
        final List<LiveTv.Channel> order = new ArrayList<LiveTv.Channel>();
        final int n = shown.size();
        final long nowMs = System.currentTimeMillis();
        int centre = Math.max(0, Math.min(n - 1, rowsFirst));
        for (int d = 0; d < n && order.size() < 3000; d++) {
            for (int side = 0; side < 2; side++) {
                int i = side == 0 ? centre + d : centre - d - 1;
                if (i < 0 || i >= n) continue;
                LiveTv.Channel c = shown.get(i);
                List<LiveTv.Programme> have = schedules.get(c.id);
                if (have != null && !have.isEmpty()) continue;
                Long at = providerAt.get(c.id);
                if (at != null && nowMs - at.longValue() < PROVIDER_RECHECK_MS) continue;
                order.add(c);
            }
        }
        if (order.isEmpty()) return;
        scanning = true;
        Thread driver = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    java.util.concurrent.ExecutorCompletionService<Object[]> done =
                        new java.util.concurrent.ExecutorCompletionService<Object[]>(scanPool);
                    for (int from = 0; from < order.size() && !destroyed && gen == scanGen; from += SCAN_CHUNK) {
                        List<LiveTv.Channel> chunk = order.subList(from, Math.min(order.size(), from + SCAN_CHUNK));
                        // The guide file first (it is in memory): rows it does carry are drawn and need no ask.
                        List<String> ids = new ArrayList<String>();
                        List<String> names = new ArrayList<String>();
                        for (LiveTv.Channel c : chunk) {
                            if (!c.epgId.isEmpty() && !ids.contains(c.epgId)) ids.add(c.epgId);
                            names.add(c.name);
                        }
                        Map<String, Object> answer = null;
                        try { answer = owner.backend().liveGuide(account, ids, names); } catch (RuntimeException ignored) { answer = null; }
                        final Map<String, List<LiveTv.Programme>> fromFile = LiveTv.schedules(chunk, answer);
                        final List<LiveTv.Channel> ask = new ArrayList<LiveTv.Channel>();
                        for (LiveTv.Channel c : chunk) {
                            List<LiveTv.Programme> have = fromFile.get(c.id);
                            if (have == null || have.isEmpty()) ask.add(c);
                        }
                        handler.post(new Runnable() {
                            @Override public void run() {
                                if (destroyed) return;
                                for (Map.Entry<String, List<LiveTv.Programme>> e : fromFile.entrySet()) {
                                    if (!e.getValue().isEmpty()) schedules.put(e.getKey(), LiveTv.longer(schedules.get(e.getKey()), e.getValue()));
                                }
                                grid.dataChanged();
                            }
                        });
                        int inFlight = 0;
                        int next = 0;
                        while ((next < ask.size() || inFlight > 0) && !destroyed && gen == scanGen) {
                            while (inFlight < 2 && next < ask.size()) {
                                final LiveTv.Channel c = ask.get(next++);
                                providerAt.put(c.id, Long.valueOf(System.currentTimeMillis()));
                                done.submit(new java.util.concurrent.Callable<Object[]>() {
                                    @Override public Object[] call() {
                                        try { return new Object[] {c, client.fullEpg(account, servers, c.id), null}; }
                                        catch (Exception e) { return new Object[] {c, null, String.valueOf(e.getMessage())}; }
                                    }
                                });
                                inFlight++;
                            }
                            Object[] r = done.take().get();
                            inFlight--;
                            final LiveTv.Channel c = (LiveTv.Channel) r[0];
                            @SuppressWarnings("unchecked") final List<LiveTv.Programme> own = (List<LiveTv.Programme>) r[1];
                            if (r[2] != null) {
                                provFail++;
                                provLastError = (String) r[2];
                            } else if (own == null || own.isEmpty()) {
                                provEmpty++;
                            } else {
                                provOk++;
                                providerSched.put(c.id, own);
                                handler.post(new Runnable() {
                                    @Override public void run() {
                                        if (destroyed) return;
                                        schedules.put(c.id, LiveTv.longer(schedules.get(c.id), own));
                                        grid.dataChanged();
                                        updateDiag();
                                    }
                                });
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Interrupted at shutdown, or one bad answer: the scan simply ends and starts again on the next pass.
                } finally {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            scanning = false;
                            if (!destroyed && gen != scanGen) startScan();
                        }
                    });
                }
            }
        }, "live-scan");
        driver.setDaemon(true);
        driver.start();
    }

    /** Every minute (every 6 s while the guide file is still being read): the clock line, the window, the guide data. */
    private void gridTick() {
        if (destroyed || !gridMode || grid == null) return;
        long nowMs = System.currentTimeMillis();
        long start = LiveTv.windowStart(nowMs / 1000, java.util.TimeZone.getDefault().getOffset(nowMs) / 1000L);
        if (start != grid.windowStart()) grid.setWindow(start);
        grid.setNow(nowMs / 1000);
        if (!guideRead || nowMs - coverageAt > TEN_MINUTES_MS) refreshCoverage();
        maybeRefreshSparse();
        if (!shown.isEmpty()) loadRows(rowsFirst, rowsLast);
        guideTries++;
        handler.removeCallbacks(guideRun);
        handler.postDelayed(guideRun, guideRead || guideTries >= 30 ? 60000 : 6000);
    }

    /** Which channels of the picked entry have guide programmes (for "Only with EPG" and for spotting a category with no guide). */
    private void refreshCoverage() {
        TvShellServer server = ShellApp.currentServer();
        if (coverageBusy || destroyed || server == null || scope.isEmpty()) return;
        coverageBusy = true;
        final List<LiveTv.Channel> list = scope;
        final TvShellServer owner = server;
        worker.execute(new Runnable() {
            @Override public void run() {
                List<String> ids = new ArrayList<String>();
                List<String> names = new ArrayList<String>();
                for (LiveTv.Channel c : list) {
                    ids.add(c.epgId);
                    names.add(c.name);
                }
                boolean[] flags = null;
                try {
                    flags = owner.backend().liveCoverage(account, ids, names);
                } catch (RuntimeException ignored) {
                    flags = null;
                }
                final boolean[] result = flags;
                handler.post(new Runnable() {
                    @Override public void run() {
                        coverageBusy = false;
                        if (destroyed || result == null) return; // the guide file is still being read: the next tick asks again
                        guideRead = true;
                        coverageAt = System.currentTimeMillis();
                        for (LiveTv.Channel c : list) covered.remove(c.id);
                        covered.addAll(LiveTv.idsWhere(list, result));
                        if (list == scope) {
                            reapplyFilter();
                            maybeRefreshSparse();
                        } else {
                            refreshCoverage(); // another entry was picked meanwhile
                        }
                    }
                });
            }
        });
    }

    private static boolean sameChannels(List<LiveTv.Channel> a, List<LiveTv.Channel> b) {
        if (a == b) return true;
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).id.equals(b.get(i).id)) return false;
        return true;
    }

    /** New coverage arrived: with "Only with EPG" on, the list may change; the selected channel stays selected if it is still there. */
    private void reapplyFilter() {
        if (!gridMode || !onlyEpg) return;
        List<LiveTv.Channel> next = LiveTv.onlyWithGuide(scope, covered, guideRead);
        if (sameChannels(next, shown)) return;
        LiveTv.Channel keep = channelAt(selectedIndex());
        shown = next;
        int at = 0;
        if (keep != null) {
            for (int i = 0; i < shown.size(); i++) {
                if (shown.get(i).id.equals(keep.id)) {
                    at = i;
                    break;
                }
            }
        }
        grid.reset(at);
        status.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        if (shown.isEmpty()) status.setText("No channel has guide information here.");
    }

    /**
     * A category where most channels have no guide (sports: the channel name is the current game) keeps its names current:
     * when it is open and the list is more than 10 minutes old, and then every 10 minutes, just that category is read again
     * and the names change if they did. The channel that is playing is not touched.
     */
    private void maybeRefreshSparse() {
        if (!gridMode || sparseBusy || !guideRead || destroyed) return;
        if (activeEntry < 0 || activeEntry >= entries.size() || !searchText.isEmpty()) return;
        final Entry entry = entries.get(activeEntry);
        if (entry.kind != KIND_CATEGORY) return;
        int have = 0;
        for (LiveTv.Channel c : scope) if (covered.contains(c.id)) have++;
        if (!LiveTv.isSparse(have, scope.size())) return;
        final long now = System.currentTimeMillis();
        if (now - Math.max(sparseAt, allLoadedAt) < TEN_MINUTES_MS) return;
        sparseAt = now;
        sparseBusy = true;
        worker.execute(new Runnable() {
            @Override public void run() {
                List<LiveTv.Channel> fresh = null;
                try {
                    fresh = client.channels(account, servers, entry.category.id);
                } catch (ProviderException ignored) {
                    fresh = null;
                } catch (RuntimeException ignored) {
                    fresh = null;
                }
                final List<LiveTv.Channel> result = fresh;
                handler.post(new Runnable() {
                    @Override public void run() {
                        sparseBusy = false;
                        if (destroyed || result == null || !LiveTv.namesDiffer(all, result)) return;
                        all = LiveTv.withNames(all, result);
                        allLoadedAt = now;
                        if (activeEntry < entries.size() && entries.get(activeEntry) == entry && searchText.isEmpty()) {
                            scope = LiveTv.inCategory(all, entry.category.id);
                            shown = onlyEpg ? LiveTv.onlyWithGuide(scope, covered, guideRead) : scope;
                            fetchedAt.clear(); // the guide may now match by the new names
                            grid.contentChanged();
                            gridSelected(selectedIndex(), grid.selectedProgramme());
                        }
                    }
                });
            }
        });
    }

    private Bitmap gridLogo(final String url) {
        if (url == null || url.isEmpty() || logos == null) return null;
        Bitmap cached = logos.get(url);
        if (cached != null) return cached;
        if (logoBusy.add(url)) {
            fetchLogo(url, new Runnable() {
                @Override public void run() {
                    logoBusy.remove(url);
                    if (grid != null) grid.invalidate();
                }
            });
        }
        return null;
    }

    // ------------------------------------------------------------------------ logos
    /** Logos come through the app's own image route (scaled and kept on disk); a few at a time. */
    private void showLogo(final ImageView view, final String url) {
        view.setTag(url);
        view.setImageDrawable(new ColorDrawable(Color.TRANSPARENT));
        if (url == null || url.isEmpty() || logos == null) return;
        Bitmap cached = logos.get(url);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        fetchLogo(url, new Runnable() {
            @Override public void run() {
                Bitmap got = logos.get(url);
                if (got != null && url.equals(view.getTag())) view.setImageBitmap(got);
            }
        });
    }

    /** Fetches one logo (kept in the memory cache) and runs {@code then} on the main thread when it is there. */
    private void fetchLogo(final String url, final Runnable then) {
        final TvShellServer server = ShellApp.currentServer();
        if (server == null || destroyed) return;
        worker.execute(new Runnable() {
            @Override public void run() {
                Bitmap bitmap = null;
                HttpURLConnection conn = null;
                InputStream in = null;
                try {
                    String address = "http://127.0.0.1:" + server.port() + "/api/image?w=112&url=" + URLEncoder.encode(url, "UTF-8");
                    conn = (HttpURLConnection) new URL(address).openConnection();
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(8000);
                    if (conn.getResponseCode() == 200) {
                        in = conn.getInputStream();
                        bitmap = BitmapFactory.decodeStream(in);
                    }
                } catch (Exception ignored) {
                    bitmap = null;
                } finally {
                    try { if (in != null) in.close(); } catch (Exception ignored) { /* nothing to do */ }
                    if (conn != null) conn.disconnect();
                }
                if (bitmap == null) return;
                logos.put(url, bitmap);
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (!destroyed) then.run();
                    }
                });
            }
        });
    }

    @Override
    public void onBackPressed() {
        // The release of a held Back (it swapped channels) can land here before the next player is up: not a "go back".
        if (android.os.SystemClock.uptimeMillis() - lastSwapAt < 1500) return;
        // In the grid, Back brings the category list back (as in the web guide); from there it closes the screen.
        if (gridMode && categoriesHidden) {
            showCategories();
            return;
        }
        if (gridMode && grid != null && grid.hasFocus() && categoryList.getCount() > 0) {
            categoryList.requestFocus();
            return;
        }
        finish();
    }

    /** Short on memory (a Stick has little): drop the logos, they are fetched again when needed. */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (logos != null && level >= TRIM_MEMORY_RUNNING_LOW) logos.evictAll();
    }

    @SuppressWarnings("unused")
    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
