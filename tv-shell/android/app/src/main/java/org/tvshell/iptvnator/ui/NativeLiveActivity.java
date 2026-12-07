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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Live TV as a real Android screen (Fire TV app, opt-in in Settings): categories on the left, channels in
 * the middle with what is on now and next, a small live picture and the programme details on the right.
 * Lists are plain recycling ListViews, so scrolling does not depend on the web view.
 *
 * <p>The login comes from the page (the web backend remembers it, see LiveTv.lastAccount), the guide from
 * the guide file the app already reads. OK opens the channel full screen in the built-in player; channel
 * up/down there comes back here and moves on. "Full guide" hands over to the web guide.
 */
public class NativeLiveActivity extends Activity {

    /** Set when this screen hands over to the web Live TV; MainActivity reads it once when it is back in front. */
    private static volatile boolean wantWeb;

    static boolean takeWantWeb() {
        boolean value = wantWeb;
        wantWeb = false;
        return value;
    }

    private static final int BG = 0xFF0B1220;
    private static final int PANEL = 0xFF111B2E;
    private static final int ACCENT = 0xFF7CC4FF;
    private static final int TEXT = 0xFFF5F5F7;
    private static final int DIM = 0xFF9AA7BD;
    private static final int KIND_SEARCH = 0, KIND_ALL = 1, KIND_CATEGORY = 2, KIND_WEB = 3;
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
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.getDefault());

    private LiveTv.Account account;
    private List<String> servers = new ArrayList<String>();
    private final List<Entry> entries = new ArrayList<Entry>();
    private List<LiveTv.Channel> all = new ArrayList<LiveTv.Channel>();
    private List<LiveTv.Channel> shown = new ArrayList<LiveTv.Channel>();
    private final Map<String, LiveTv.NowNext> nowNext = new HashMap<String, LiveTv.NowNext>();
    private int activeEntry = 1;
    private String searchText = "";
    private boolean destroyed;
    private boolean failed;
    private int guideTries;
    private int fullScreenIndex = -1;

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
        account = LiveTv.lastAccount();
        if (account == null) {
            // Nothing has asked the provider yet (the page has not been used): the web screen does it.
            wantWeb = true;
            finish();
            return;
        }
        servers.add(account.server);
        for (String s : ServerPair.servers()) if (!servers.contains(s)) servers.add(s);
        logos = new LruCache<String, Bitmap>(8 * 1024) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        buildScreen();
        setContentView(root);
        preview = new PreviewPlayer(this, root, null);
        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (account == null || root == null) return;
        hideSystemUi();
        int zap = NativePlayerActivity.takeZap();
        if (zap != 0 && fullScreenIndex >= 0 && !shown.isEmpty()) {
            // Channel up/down in the full-screen player: move on here and open the next channel.
            int next = Math.max(0, Math.min(shown.size() - 1, fullScreenIndex + zap));
            channelList.setSelection(next);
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
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        if (preview != null) preview.stop();
        worker.shutdownNow();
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
        content.addView(categoryList, new LinearLayout.LayoutParams(dp(240), ViewGroup.LayoutParams.MATCH_PARENT));

        FrameLayout middle = new FrameLayout(this);
        channelList = list(BG);
        channelAdapter = new ChannelAdapter();
        channelList.setAdapter(channelAdapter);
        middle.addView(channelList, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        status = text(18, DIM, false);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(24), dp(24), dp(24), dp(24));
        status.setText("Loading channels…");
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
        hint.setText("OK: full screen   •   Menu: search   •   Back: close");
        right.addView(hint);
        content.addView(right, new LinearLayout.LayoutParams(dp(380), ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        categoryList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Entry e = entries.get(position);
                // Not again for the row that is already showing (re-laying out the list reports it as selected once more).
                if ((e.kind == KIND_ALL || e.kind == KIND_CATEGORY) && !(position == activeEntry && searchText.isEmpty())) chooseEntry(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        categoryList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                Entry e = entries.get(position);
                if (e.kind == KIND_SEARCH) askSearch();
                else if (e.kind == KIND_WEB) {
                    wantWeb = true;
                    finish();
                } else {
                    chooseEntry(position);
                    channelList.requestFocus();
                }
            }
        });
        channelList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                showInfo(position);
                schedulePreview();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        channelList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                openFullScreen(position);
            }
        });
    }

    // ----------------------------------------------------------------------- data
    private void load() {
        failed = false;
        status.setVisibility(View.VISIBLE);
        status.setText("Loading channels…");
        worker.execute(new Runnable() {
            @Override public void run() {
                List<LiveTv.Category> cats = null;
                List<LiveTv.Channel> chans = null;
                String error = null;
                try {
                    cats = client.categories(account, servers);
                    chans = client.channels(account, servers);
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
                            channelList.requestFocus();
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
        entries.clear();
        entries.add(new Entry(KIND_SEARCH, "Search…", null));
        entries.add(new Entry(KIND_ALL, "All channels", null));
        for (LiveTv.Category c : cats) entries.add(new Entry(KIND_CATEGORY, c.name, c));
        entries.add(new Entry(KIND_WEB, "Full guide (web)", null));
        categoryAdapter.notifyDataSetChanged();
        status.setVisibility(chans.isEmpty() ? View.VISIBLE : View.GONE);
        if (chans.isEmpty()) status.setText("No live channels found.");
        chooseEntry(1);
        categoryList.setSelection(1);
        channelList.requestFocus();
    }

    private void chooseEntry(int position) {
        if (position < 0 || position >= entries.size()) return;
        Entry e = entries.get(position);
        activeEntry = position;
        searchText = "";
        shown = e.kind == KIND_CATEGORY ? LiveTv.inCategory(all, e.category.id) : all;
        showResults();
    }

    private void showResults() {
        categoryAdapter.notifyDataSetChanged();
        channelAdapter.notifyDataSetChanged();
        channelList.setSelection(0);
        status.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        if (shown.isEmpty()) status.setText(searchText.isEmpty() ? "No channels here." : "No channel matches “" + searchText + "”.");
        showInfo(0);
        schedulePreview();
        guideTries = 0;
        handler.removeCallbacks(guideRun);
        handler.postDelayed(guideRun, 200);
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
                    shown = LiveTv.search(all, q);
                    showResults();
                    channelList.requestFocus();
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    /** Asks the guide file for what is on now and next on the channels shown (the first batch), and again soon. */
    private void refreshGuide() {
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
                        showInfo(channelList.getSelectedItemPosition());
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
        return clock.format(new Date(p.startSec * 1000)) + "–" + clock.format(new Date(p.stopSec * 1000));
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
        if (channelAt(channelList.getSelectedItemPosition()) == null) {
            if (preview != null) preview.stop();
            return;
        }
        handler.postDelayed(previewRun, PREVIEW_DWELL_MS);
    }

    private void startPreview() {
        if (destroyed || preview == null) return;
        LiveTv.Channel c = channelAt(channelList.getSelectedItemPosition());
        if (c == null || slot.getWidth() < 16) return;
        int[] at = new int[2];
        slot.getLocationInWindow(at);
        preview.start(streamFor(c), at[0], at[1], slot.getWidth(), slot.getHeight());
    }

    private void openFullScreen(int position) {
        LiveTv.Channel c = channelAt(position);
        if (c == null) return;
        handler.removeCallbacks(previewRun);
        if (preview != null) preview.stop();
        fullScreenIndex = position;
        startActivity(NativePlayerActivity.intent(this, streamFor(c), c.name));
    }

    // ------------------------------------------------------------------------ keys
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            askSearch();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) {
            if (!shown.isEmpty()) {
                int step = keyCode == KeyEvent.KEYCODE_CHANNEL_UP ? -1 : 1;
                int next = Math.max(0, Math.min(shown.size() - 1, channelList.getSelectedItemPosition() + step));
                channelList.setSelection(next);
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
            t.setText(position == 0 && !searchText.isEmpty() ? "Search…" : e.label);
            t.setTextColor(active ? ACCENT : (e.kind == KIND_SEARCH || e.kind == KIND_WEB ? DIM : TEXT));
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
            row.name.setText(c.name);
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
                final Bitmap shownBitmap = bitmap;
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (!destroyed && url.equals(view.getTag())) view.setImageBitmap(shownBitmap);
                    }
                });
            }
        });
    }

    @Override
    public void onBackPressed() {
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
