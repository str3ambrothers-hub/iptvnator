package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

/**
 * Two streams side by side, equal size. Sound comes from the highlighted one only. Remote:
 * Left/Right choose which one has the sound, OK or Play/Pause pauses it, Fast-forward and Rewind seek
 * a movie or episode, Menu replaces the highlighted one (the other keeps playing), Back closes both.
 */
public class DualStreamActivity extends Activity {
    private static final String EXTRA_URLS = "urls";
    private static final String EXTRA_TITLES = "titles";
    private static final String EXTRA_ACTIVE = "active";
    private static final int MAX_RETRIES = 3;

    static Intent intent(Context context, String[] urls, String[] titles, int active) {
        return new Intent(context, DualStreamActivity.class)
            .putExtra(EXTRA_URLS, urls).putExtra(EXTRA_TITLES, titles).putExtra(EXTRA_ACTIVE, active);
    }

    /** One side of the screen. */
    private final class Side {
        final int index;
        final String url;
        final String title;
        final boolean live;
        final FrameLayout frame;
        final PlayerView view;
        final TextView label;
        final TextView note;
        final View border;
        final TextView soundButton;
        ExoPlayer player;
        int retries;

        Side(int index, String url, String title) {
            this.index = index;
            this.url = url;
            this.title = title == null ? "" : title;
            this.live = NativePlayerActivity.looksLive(url);
            frame = new FrameLayout(DualStreamActivity.this);
            frame.setBackgroundColor(Color.BLACK);
            view = new PlayerView(DualStreamActivity.this);
            view.setUseController(false);
            view.setKeepScreenOn(true);
            view.setFocusable(false);
            view.setResizeMode(pictureMode());
            view.setShutterBackgroundColor(Color.BLACK);
            frame.addView(view, new FrameLayout.LayoutParams(-1, -1));
            label = new TextView(DualStreamActivity.this);
            label.setText(this.title);
            label.setTextColor(Color.WHITE);
            label.setTextSize(16);
            label.setSingleLine(true);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            label.setBackgroundColor(0xB3000000);
            label.setPadding(16, 8, 16, 8);
            FrameLayout.LayoutParams labelParams = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
            labelParams.rightMargin = 190;
            frame.addView(label, labelParams);
            note = new TextView(DualStreamActivity.this);
            note.setTextColor(Color.WHITE);
            note.setTextSize(18);
            note.setGravity(Gravity.CENTER);
            note.setVisibility(View.GONE);
            frame.addView(note, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
            // A button on each screen for its sound (mouse or touch; with the remote, OK opens the same menu).
            soundButton = new TextView(DualStreamActivity.this);
            soundButton.setText("\u266A Sound");
            soundButton.setTextColor(Color.WHITE);
            soundButton.setTextSize(16);
            soundButton.setBackgroundColor(0xCC2F6FED);
            soundButton.setPadding(20, 8, 20, 8);
            soundButton.setClickable(true);
            soundButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    setActive(Side.this.index);
                    showSoundMenu(Side.this.index);
                }
            });
            frame.addView(soundButton, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
            // The highlight is a frame around the screen (not a fill, which would colour the bars beside the picture).
            border = new View(DualStreamActivity.this);
            GradientDrawable edge = new GradientDrawable();
            edge.setColor(Color.TRANSPARENT);
            edge.setStroke(8, 0xFF2F6FED);
            border.setBackground(edge);
            border.setVisibility(View.GONE);
            frame.addView(border, new FrameLayout.LayoutParams(-1, -1));
        }

        void open() {
            release();
            DefaultRenderersFactory renderers = org.tvshell.iptvnator.flavor.Extras.renderers(DualStreamActivity.this, MovieSound.ownFirst())
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
                .setEnableDecoderFallback(true);
            DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000)
                .setUserAgent("VLC/3.0.20 LibVLC/3.0.20");
            final ExoPlayer p = new ExoPlayer.Builder(DualStreamActivity.this, renderers)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(DualStreamActivity.this).setDataSourceFactory(http))
                .build();
            player = p;
            // Said explicitly for both players, and no audio-focus handling, so neither one silences the other.
            p.setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), false);
            if (!live && new org.tvshell.iptvnator.Prefs(DualStreamActivity.this).englishAudio()) AudioPick.preferEnglish(p);
            p.addListener(new Player.Listener() {
                @Override public void onIsPlayingChanged(boolean playing) {
                    if (playing) {
                        retries = 0;
                        note.setVisibility(View.GONE);
                    }
                }

                @Override public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_BUFFERING && !p.isPlaying()) showNote("Loading…");
                    else if (state == Player.STATE_READY) note.setVisibility(View.GONE);
                }

                @Override public void onPlayerError(PlaybackException error) {
                    if (player != p || isFinishing()) return;
                    if (MovieSound.takeOver(error)) {
                        final long at = Math.max(0, p.getCurrentPosition());
                        open();
                        if (!live && player != null) player.seekTo(at);
                        return;
                    }
                    if (retries < MAX_RETRIES) {
                        retries++;
                        showNote("Reconnecting…");
                        final long at = Math.max(0, p.getCurrentPosition());
                        handler.postDelayed(new Runnable() {
                            @Override public void run() {
                                if (player == p && !isFinishing()) {
                                    open();
                                    if (!live && player != null) player.seekTo(at);
                                }
                            }
                        }, 2000L * retries);
                        return;
                    }
                    String why = error.getErrorCodeName();
                    Throwable c = error.getCause();
                    if (c instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                        why += " " + ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) c).responseCode;
                    }
                    showNote("Could not play (" + why + "). If your plan allows one screen at a time, the second stream is refused. Menu: pick another.");
                }
            });
            view.setPlayer(p);
            p.setMediaItem(MediaItem.fromUri(Uri.parse(url)));
            applyAudio(this, p);
            p.setPlayWhenReady(true);
            p.prepare();
        }

        void showNote(String text) {
            note.setText(text);
            note.setBackgroundColor(0xB3000000);
            note.setPadding(24, 16, 24, 16);
            note.setVisibility(View.VISIBLE);
        }

        void release() {
            if (player != null) {
                try { player.release(); } catch (RuntimeException ignored) { }
                player = null;
            }
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Side[] sides = new Side[2];
    private int active;
    private boolean stacked;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String[] urls = getIntent().getStringArrayExtra(EXTRA_URLS);
        String[] titles = getIntent().getStringArrayExtra(EXTRA_TITLES);
        if (urls == null || urls.length < 2 || urls[0] == null || urls[1] == null) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        active = getIntent().getIntExtra(EXTRA_ACTIVE, 0) == 1 ? 1 : 0;
        LinearLayout row = new LinearLayout(this);
        stacked = new org.tvshell.iptvnator.Prefs(this).dualStacked();
        row.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setBackgroundColor(Color.BLACK);
        for (int i = 0; i < 2; i++) {
            sides[i] = new Side(i, urls[i], titles != null && titles.length > i ? titles[i] : "");
            LinearLayout.LayoutParams lp = stacked ? new LinearLayout.LayoutParams(-1, 0, 1f) : new LinearLayout.LayoutParams(0, -1, 1f);
            lp.setMargins(4, 4, 4, 4);
            row.addView(sides[i].frame, lp);
        }
        setContentView(row);
        row.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setActive(active);
        sides[0].open();
        sides[1].open();
    }

    /** Applies mute, output device and the highlight rule to both players. */
    private void applyAudio(Side s, ExoPlayer p) {
        if (p == null) return;
        boolean anyPrivate = DualStream.anyPrivate(this);
        float volume;
        if (DualStream.muted(s.index)) volume = 0f;
        else if (anyPrivate) volume = 1f; // each person hears their own screen
        else volume = s.index == active ? 1f : 0f; // one sound at a time: the highlighted screen
        p.setVolume(volume);
        try {
            android.media.AudioDeviceInfo own = DualStream.deviceById(this, DualStream.outId(s.index));
            // A screen with its own device plays there; with a device in use elsewhere, the others are kept on the TV.
            p.setPreferredAudioDevice(own != null ? own : (anyPrivate ? DualStream.tvOutput(this) : null));
        } catch (RuntimeException ignored) {
            // the device went away: normal routing
        }
    }

    private void applyAllAudio() {
        for (Side s : sides) if (s != null) applyAudio(s, s.player);
        refreshLabels();
    }

    private void refreshLabels() {
        boolean anyPrivate = DualStream.anyPrivate(this);
        for (Side s : sides) {
            if (s == null) continue;
            boolean heard = !DualStream.muted(s.index) && (anyPrivate || s.index == active);
            boolean own = DualStream.deviceById(this, DualStream.outId(s.index)) != null;
            s.label.setText((DualStream.muted(s.index) ? "\uD83D\uDD07  " : own ? "\uD83C\uDFA7  " : heard ? "\u266A  " : "") + s.title);
        }
    }

    /** The highlighted screen has the sound (unless a screen has its own device); the highlight is a frame. */
    private void setActive(int index) {
        active = index;
        for (Side s : sides) s.border.setVisibility(s.index == index ? View.VISIBLE : View.GONE);
        applyAllAudio();
    }

    // ---- Menus: OK or Menu on the remote opens the menu of the highlighted screen.
    private boolean leavingForSettings;

    /** Fit keeps the whole picture; Fill crops the edges to cover the screen; Stretch covers it and distorts. */
    private int pictureMode() {
        int mode = new org.tvshell.iptvnator.Prefs(this).dualPicture();
        return mode == 1 ? AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            : mode == 2 ? AspectRatioFrameLayout.RESIZE_MODE_FILL : AspectRatioFrameLayout.RESIZE_MODE_FIT;
    }

    private void showMenu() {
        final Side s = sides[active];
        final boolean paused = s.player != null && !s.player.getPlayWhenReady();
        final String[] items = {
            paused ? "Play" : "Pause",
            "Sound and Bluetooth\u2026",
            "Picture: " + new String[] {"Fit (whole picture)", "Fill (crops the edges)", "Stretch (distorts)"}[new org.tvshell.iptvnator.Prefs(this).dualPicture()] + " \u2013 change",
            "Replace this screen",
            "Close dual screen"};
        new android.app.AlertDialog.Builder(this)
            .setTitle(s.title.isEmpty() ? "This screen" : s.title)
            .setItems(items, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    if (which == 0) {
                        if (s.player != null) { if (paused) s.player.play(); else s.player.pause(); }
                    } else if (which == 1) {
                        showSoundMenu(s.index);
                    } else if (which == 2) {
                        org.tvshell.iptvnator.Prefs pr = new org.tvshell.iptvnator.Prefs(DualStreamActivity.this);
                        pr.setDualPicture((pr.dualPicture() + 1) % 3);
                        for (Side side : sides) side.view.setResizeMode(pictureMode());
                    } else if (which == 3) {
                        Side keep = sides[1 - s.index];
                        if (DualStream.begin(DualStreamActivity.this, keep.url, keep.title, s.index)) finish();
                    } else {
                        finish();
                    }
                }
            })
            .show();
    }

    private void showSoundMenu(final int side) {
        final java.util.List<android.media.AudioDeviceInfo> devices = DualStream.externalOutputs(this);
        final java.util.ArrayList<String> items = new java.util.ArrayList<String>();
        boolean muted = DualStream.muted(side);
        items.add(muted ? "Sound is OFF \u2013 turn it on" : "Sound is ON \u2013 turn it off");
        boolean onTv = DualStream.deviceById(this, DualStream.outId(side)) == null;
        items.add((onTv ? "\u2713 " : "") + "Play through the TV");
        for (android.media.AudioDeviceInfo d : devices) {
            items.add((d.getId() == DualStream.outId(side) ? "\u2713 " : "") + "Play through " + d.getProductName());
        }
        items.add("Find a Bluetooth device\u2026");
        new android.app.AlertDialog.Builder(this)
            .setTitle(sides[side].title.isEmpty() ? "Sound for this screen" : "Sound: " + sides[side].title)
            .setItems(items.toArray(new String[0]), new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int which) {
                    if (which == 0) {
                        DualStream.setMuted(side, !DualStream.muted(side));
                    } else if (which == 1) {
                        DualStream.setOut(side, -1);
                    } else if (which <= devices.size() + 1) {
                        DualStream.setOut(side, devices.get(which - 2).getId());
                        DualStream.setMuted(side, false);
                    } else {
                        // Pairing is done in the Fire TV's own Bluetooth screen; the dual screen stays open behind it.
                        leavingForSettings = true;
                        android.widget.Toast.makeText(DualStreamActivity.this,
                            "Pair the speaker or headphones, then come back and open Sound again.",
                            android.widget.Toast.LENGTH_LONG).show();
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
                        } catch (RuntimeException e) {
                            leavingForSettings = false;
                            android.widget.Toast.makeText(DualStreamActivity.this,
                                "Open the Fire TV settings, Controllers & Bluetooth Devices, to pair a device.",
                                android.widget.Toast.LENGTH_LONG).show();
                        }
                        return;
                    }
                    applyAllAudio();
                }
            })
            .show();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event);
        Side s = sides[active];
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (stacked) {
                    if (!s.live && s.player != null) s.player.seekTo(Math.max(0, s.player.getCurrentPosition() - 15_000));
                } else setActive(0);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (stacked) {
                    if (!s.live && s.player != null) s.player.seekTo(s.player.getCurrentPosition() + 15_000);
                } else setActive(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MENU:
                if (event.getRepeatCount() == 0) showMenu();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (event.getRepeatCount() == 0 && s.player != null) {
                    if (s.player.getPlayWhenReady()) s.player.pause(); else s.player.play();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (!s.live && s.player != null) s.player.seekTo(s.player.getCurrentPosition() + 15_000);
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (!s.live && s.player != null) s.player.seekTo(Math.max(0, s.player.getCurrentPosition() - 15_000));
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (stacked) {
                    setActive(0);
                } else if (!s.live && s.player != null) s.player.seekTo(s.player.getCurrentPosition() + 30_000);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (stacked) {
                    setActive(1);
                } else if (!s.live && s.player != null) s.player.seekTo(Math.max(0, s.player.getCurrentPosition() - 30_000));
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    @Override
    protected void onStop() {
        // Nothing keeps playing in the background: both connections are freed.
        super.onStop();
        if (!isFinishing() && !leavingForSettings) finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        leavingForSettings = false;
        applyAllAudio(); // a device paired or removed meanwhile
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        for (Side s : sides) if (s != null) s.release();
        super.onDestroy();
    }
}
