package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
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
            view.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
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
            frame.addView(label, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
            note = new TextView(DualStreamActivity.this);
            note.setTextColor(Color.WHITE);
            note.setTextSize(18);
            note.setGravity(Gravity.CENTER);
            note.setVisibility(View.GONE);
            frame.addView(note, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        }

        void open() {
            release();
            DefaultRenderersFactory renderers = new DefaultRenderersFactory(DualStreamActivity.this)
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
            if (!live && new org.tvshell.iptvnator.Prefs(DualStreamActivity.this).englishAudio()) {
                p.setTrackSelectionParameters(p.getTrackSelectionParameters().buildUpon()
                    .setPreferredAudioLanguage("en").build());
            }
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

    /** True when one screen's sound goes to headphones and the other stays on the TV. */
    private boolean privateSound() {
        return DualStream.privateSide() >= 0 && DualStream.headphones(this) != null;
    }

    private void applyAudio(Side s, ExoPlayer p) {
        if (p == null) return;
        if (privateSound()) {
            // Both play. The chosen screen goes to the headphones, the other is kept on the TV's own output.
            // (Whether the Fire TV keeps the TV speakers alive while a Bluetooth device is connected is up to its system.)
            p.setVolume(1f);
            try {
                p.setPreferredAudioDevice(s.index == DualStream.privateSide()
                    ? DualStream.headphones(this) : DualStream.tvOutput(this));
            } catch (RuntimeException ignored) {
                // the device went away: normal routing
            }
        } else {
            p.setVolume(s.index == active ? 1f : 0f);
        }
    }

    /** The highlighted side has the sound; the other is muted (unless private sound is on). */
    private void setActive(int index) {
        active = index;
        for (Side s : sides) {
            boolean on = s.index == index;
            s.frame.setBackgroundColor(on ? 0xFF2F6FED : Color.BLACK);
            s.label.setText((on ? "♪  " : "") + s.title);
            if (s.player != null) applyAudio(s, s.player);
        }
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
            case KeyEvent.KEYCODE_MENU:
                if (event.getRepeatCount() == 0) {
                    // Replace the highlighted one; the other stays and is picked up again next to the new one.
                    Side keep = sides[1 - active];
                    if (DualStream.begin(this, keep.url, keep.title, active)) finish();
                }
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    @Override
    protected void onStop() {
        // Nothing keeps playing in the background: both connections are freed.
        super.onStop();
        if (!isFinishing()) finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        for (Side s : sides) if (s != null) s.release();
        super.onDestroy();
    }
}
