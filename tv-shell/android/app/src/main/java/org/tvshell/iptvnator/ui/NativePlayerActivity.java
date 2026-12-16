package org.tvshell.iptvnator.ui;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.ui.PlayerView;

import org.tvshell.iptvnator.R;
import org.tvshell.iptvnator.flavor.Extras;

/**
 * The built-in video player: Media3 ExoPlayer with the device's own decoders only (no software
 * FFmpeg decoders, which are GPL). Handles the formats the WebView cannot (AC3/E-AC3 audio, MKV,
 * raw MPEG-TS) as far as the hardware allows. Remote: OK/Enter shows the controls, Left/Right
 * seek, Back closes.
 */
public class NativePlayerActivity extends android.app.Activity {

    private static final String EXTRA_URL = "url";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_LIVE = "live";
    private static final String EXTRA_START_MS = "startMs";
    private static final String EXTRA_NEXT = "next";

    /** The next episode's button shows when this little is left (and the video is longer than 3 minutes). */
    static final long NEXT_SHOWS_MS = 90_000;
    /** How long it stays on its own before fading away, as the playback controls do. */
    static final long NEXT_FADES_MS = 6_000;

    /** True when the button should be on screen for a video at {@code positionMs} of {@code durationMs}. */
    static boolean nextDue(long positionMs, long durationMs) {
        return durationMs > 180_000 && positionMs >= 0 && durationMs - positionMs <= NEXT_SHOWS_MS;
    }

    /** Unfinished on-demand links that follow, in order (the episodes after this one). */
    private final java.util.ArrayList<String> queue = new java.util.ArrayList<String>();

    /** Where each movie or episode of the last session stopped, oldest first; read once by MainActivity and handed to the page. */
    private static final java.util.LinkedHashMap<String, long[]> reports = new java.util.LinkedHashMap<String, long[]>();

    /** Each is {url, positionMs, durationMs}; empty when nothing on demand was played. Read once. */
    static synchronized List<Object[]> takeReports() {
        List<Object[]> out = new ArrayList<Object[]>();
        for (java.util.Map.Entry<String, long[]> e : reports.entrySet()) {
            out.add(new Object[] {e.getKey(), e.getValue()[0], e.getValue()[1]});
        }
        reports.clear();
        return out;
    }

    private static synchronized void report(String url, long positionMs, long durationMs) {
        reports.put(url, new long[] {positionMs, durationMs});
    }

    /** Positions seen while the player closed (key press / stop / destroy), shown in the page's Stats box. */
    private static volatile String closeDebug = "";
    private final android.os.Handler autoHideHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private long lastKeyAtMs;
    private long backKeyPosMs = -1;
    private long backKeyAtMs;

    static String takeCloseDebug() {
        String d = closeDebug;
        closeDebug = "";
        return d;
    }

    /** Channel change asked for in the last live session (-1 previous, +1 next, 0 none); read once by MainActivity. */
    private static volatile int pendingZap;
    /** Holding Back in the last live session asked for the channel watched before; read once by NativeLiveActivity. */
    private static volatile boolean pendingLast;
    private static final String EXTRA_CAN_LAST = "canLast";
    /** How long Back is held before it means "previous channel" instead of "leave". */
    private static final long HOLD_BACK_MS = 800;
    private long backDownAt;
    private boolean backHoldDone;

    static boolean takeLast() {
        boolean last = pendingLast;
        pendingLast = false;
        return last;
    }

    /** Marks a live full-screen request as having a channel watched before it (holding Back then switches to it). */
    static Intent withLastChannel(Intent intent) {
        return intent.putExtra(EXTRA_CAN_LAST, true);
    }

    static int takeZap() {
        int zap = pendingZap;
        pendingZap = 0;
        return zap;
    }

    /** Provider live URLs have no /movie/ or /series/ part; those two are on demand. */
    static boolean looksLive(String url) {
        return url != null && !url.contains("/movie/") && !url.contains("/series/");
    }

    private boolean live;

    private ExoPlayer player;
    private PlayerView view;

    public static Intent intent(Context context, String url, String title) {
        return intent(context, url, title, 0);
    }

    /** {@code startMs}: start there instead of at the beginning (movies and episodes only). */
    public static Intent intent(Context context, String url, String title, long startMs) {
        return intent(context, url, title, startMs, null);
    }

    /** {@code next}: links of the episodes that follow, in order (null or empty = none: no "Next episode" button). */
    public static Intent intent(Context context, String url, String title, long startMs, String[] next) {
        Intent intent = new Intent(context, NativePlayerActivity.class);
        if (next != null && next.length > 0) intent.putExtra(EXTRA_NEXT, next);
        if (startMs > 0) intent.putExtra(EXTRA_START_MS, startMs);
        intent.putExtra(EXTRA_URL, url);
        intent.putExtra(EXTRA_TITLE, title == null ? "" : title);
        intent.putExtra(EXTRA_LIVE, looksLive(url));
        return intent;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String url = getIntent().getStringExtra(EXTRA_URL);
        if (url == null || url.isEmpty()) {
            finish();
            return;
        }
        // Dual streaming: the first stream was kept (Menu), and this is the second one picked: show both.
        if (DualStream.complete(this, url, getIntent().getStringExtra(EXTRA_TITLE))) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        live = getIntent().getBooleanExtra(EXTRA_LIVE, false);
        pendingZap = 0;
        pendingLast = false;
        view = new PlayerView(this);
        view.setKeepScreenOn(true);
        view.setControllerShowTimeoutMs(4000);
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(android.graphics.Color.BLACK);
        root.addView(view, new android.widget.FrameLayout.LayoutParams(-1, -1));
        // A visible way out, shown together with the playback controls (touch, mouse or remote).
        final android.widget.Button back = new android.widget.Button(this);
        back.setText("\u2190  Back");
        back.setAllCaps(false);
        back.setTextColor(android.graphics.Color.WHITE);
        back.setTextSize(18);
        // Dark when idle; bright blue with a white edge when the remote, mouse or touch is on it.
        android.graphics.drawable.StateListDrawable backBg = new android.graphics.drawable.StateListDrawable();
        int[][] lit = {
            {android.R.attr.state_focused}, {android.R.attr.state_hovered}, {android.R.attr.state_pressed}};
        for (int[] state : lit) {
            android.graphics.drawable.GradientDrawable on = new android.graphics.drawable.GradientDrawable();
            on.setColor(0xFF2F6FED);
            on.setStroke(4, android.graphics.Color.WHITE);
            on.setCornerRadius(8);
            backBg.addState(state, on);
        }
        android.graphics.drawable.GradientDrawable off = new android.graphics.drawable.GradientDrawable();
        off.setColor(0xB3000000);
        off.setCornerRadius(8);
        backBg.addState(new int[0], off);
        back.setBackground(backBg);
        back.setFocusable(true);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        float density = getResources().getDisplayMetrics().density;
        android.widget.FrameLayout.LayoutParams backParams = new android.widget.FrameLayout.LayoutParams(-2, -2,
            android.view.Gravity.TOP | android.view.Gravity.START);
        backParams.setMargins((int) (24 * density), (int) (24 * density), 0, 0);
        root.addView(back, backParams);
        // Phone app only (the TV app has no such button): send this stream to a TV on the Wi-Fi.
        final View cast = Extras.addCastButton(this, root, backBg.getConstantState().newDrawable(), density, url,
            getIntent().getStringExtra(EXTRA_TITLE), new java.util.function.Supplier<String>() {
                // The playing sound's type, so the phone app can convert a DTS film's sound for the TV.
                @Override public String get() {
                    androidx.media3.common.Format f = player == null ? null : player.getAudioFormat();
                    if (f == null) f = seenAudio;
                    return f == null ? null : f.sampleMimeType;
                }
            }, new Runnable() {
                @Override public void run() {
                    if (player != null) player.pause();
                    finish();
                }
            });
        // TV app only (the phone has the Cast button there): keep this stream and go pick a second one.
        final android.widget.Button dual = new android.widget.Button(this);
        dual.setText("Dual screen");
        dual.setAllCaps(false);
        dual.setTextColor(android.graphics.Color.WHITE);
        dual.setTextSize(18);
        dual.setBackground(backBg.getConstantState().newDrawable());
        dual.setFocusable(true);
        dual.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startDual(); }
        });
        android.widget.FrameLayout.LayoutParams dualParams = new android.widget.FrameLayout.LayoutParams(-2, -2,
            android.view.Gravity.TOP | android.view.Gravity.END);
        dualParams.setMargins(0, (int) (24 * density), (int) (24 * density), 0);
        final boolean dualOffered = cast == null && new org.tvshell.iptvnator.Prefs(this).dualStream();
        if (dualOffered) root.addView(dual, dualParams);
        dual.setVisibility(View.GONE);
        view.setControllerVisibilityListener(new PlayerView.ControllerVisibilityListener() {
            @Override public void onVisibilityChanged(int visibility) {
                dual.setVisibility(dualOffered && visibility == View.VISIBLE ? View.VISIBLE : View.GONE);
                back.setVisibility(visibility == View.VISIBLE ? View.VISIBLE : View.GONE);
                if (cast != null) cast.setVisibility(visibility == View.VISIBLE ? View.VISIBLE : View.GONE);
            }
        });
        String[] following = getIntent().getStringArrayExtra(EXTRA_NEXT);
        if (!live && following != null) {
            for (String link : following) if (link != null && !link.isEmpty()) queue.add(link);
        }
        if (!queue.isEmpty()) buildNextButton(root, density);
        setContentView(root);
        if (live) {
            // A live channel has no timeline or seeking: keep only play/pause and the Back button.
            view.setShowFastForwardButton(false);
            view.setShowRewindButton(false);
            view.setShowNextButton(false);
            view.setShowPreviousButton(false);
            for (int id : new int[] {
                androidx.media3.ui.R.id.exo_progress, androidx.media3.ui.R.id.exo_position,
                androidx.media3.ui.R.id.exo_duration}) {
                View part = view.findViewById(id);
                if (part != null) part.setVisibility(View.GONE);
            }
        }
        view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        startPlayer(url, false, live ? 0 : getIntent().getLongExtra(EXTRA_START_MS, 0));
    }

    // ---- "Next episode": shows near the end, fades like the controls, comes back (and stays) on a remote key.
    private android.widget.Button nextButton;
    /** 0 not due, 1 showing for a moment, 2 faded away, 3 brought back by the remote: stays until the next episode starts. */
    private int nextState;
    private final android.os.Handler nextHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable nextFade = new Runnable() {
        @Override public void run() {
            if (nextState != 1 || nextButton == null) return;
            nextState = 2;
            nextButton.animate().alpha(0f).setDuration(400).withEndAction(new Runnable() {
                @Override public void run() { if (nextState == 2 && nextButton != null) nextButton.setVisibility(View.GONE); }
            }).start();
        }
    };
    private final Runnable nextTick = new Runnable() {
        @Override public void run() {
            if (isFinishing() || nextButton == null) return;
            if (player != null) {
                boolean due = nextDue(player.getCurrentPosition(), player.getDuration());
                if (due && nextState == 0) {
                    nextState = 1;
                    revealNext();
                    nextHandler.postDelayed(nextFade, NEXT_FADES_MS);
                } else if (!due && nextState != 0) {
                    // Moved back out of the last minute and a half (a rewind): not offered until it is due again.
                    nextHandler.removeCallbacks(nextFade);
                    nextState = 0;
                    nextButton.animate().cancel();
                    nextButton.setVisibility(View.GONE);
                }
            }
            nextHandler.postDelayed(this, 1000);
        }
    };

    private void revealNext() {
        nextButton.animate().cancel();
        nextButton.setAlpha(1f);
        nextButton.setVisibility(View.VISIBLE);
    }

    private void buildNextButton(android.widget.FrameLayout root, float density) {
        nextButton = new android.widget.Button(this);
        nextButton.setText("Next episode  \u25B6");
        nextButton.setAllCaps(false);
        nextButton.setTextColor(android.graphics.Color.WHITE);
        nextButton.setTextSize(20);
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        int[][] lit = {
            {android.R.attr.state_focused}, {android.R.attr.state_hovered}, {android.R.attr.state_pressed}};
        for (int[] state : lit) {
            android.graphics.drawable.GradientDrawable on = new android.graphics.drawable.GradientDrawable();
            on.setColor(0xFF2F6FED);
            on.setStroke(4, android.graphics.Color.WHITE);
            on.setCornerRadius(8);
            bg.addState(state, on);
        }
        android.graphics.drawable.GradientDrawable off = new android.graphics.drawable.GradientDrawable();
        off.setColor(0xCC000000);
        off.setStroke(2, 0x88FFFFFF);
        off.setCornerRadius(8);
        bg.addState(new int[0], off);
        nextButton.setBackground(bg);
        nextButton.setFocusable(true);
        nextButton.setVisibility(View.GONE);
        nextButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { playNext(); }
        });
        android.widget.FrameLayout.LayoutParams params = new android.widget.FrameLayout.LayoutParams(-2, -2,
            android.view.Gravity.BOTTOM | android.view.Gravity.END);
        // Above the controls' timeline, so the two never cover each other.
        params.setMargins(0, 0, (int) (32 * density), (int) (120 * density));
        root.addView(nextButton, params);
        nextHandler.postDelayed(nextTick, 1000);
    }

    /** The next episode starts now (the button, or the end of this one). This one counts as watched. */
    private void playNext() {
        if (queue.isEmpty() || player == null || isFinishing()) return;
        remember(true);
        String nextUrl = queue.remove(0);
        getIntent().putExtra(EXTRA_URL, nextUrl);
        getIntent().putExtra(EXTRA_TITLE, "");
        getIntent().removeExtra(EXTRA_START_MS);
        nextHandler.removeCallbacks(nextFade);
        nextState = 0;
        if (nextButton != null) {
            nextButton.animate().cancel();
            nextButton.setVisibility(View.GONE);
            if (queue.isEmpty()) {
                nextHandler.removeCallbacks(nextTick);
                ((android.view.ViewGroup) nextButton.getParent()).removeView(nextButton);
                nextButton = null;
            }
        }
        sourceRetries = 0;
        serverSwitches = 0;
        startPlayer(nextUrl, false, 0);
        if (view != null) view.requestFocus();
    }

    private boolean softwareDecoders;
    /** Reading the stream failed (a bad or refused response, not a codec): tries made again so far. */
    private int sourceRetries;
    private static final int MAX_SOURCE_RETRIES = 2;
    private static final long STALL_MS = 15_000;
    private static final int MAX_SERVER_SWITCHES = 3;
    private int serverSwitches;
    private final android.os.Handler stallHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    /** Moves the stream to the other server of the login (main <-> backup) from where it stopped. */
    private boolean switchServer(String failedUrl) {
        if (isFinishing() || player == null || serverSwitches >= MAX_SERVER_SWITCHES) return false;
        String moved = ServerPair.switchTo(failedUrl);
        if (moved == null) return false;
        serverSwitches++;
        sourceRetries = 0;
        Toast.makeText(getApplicationContext(), "Switching to the other server…", Toast.LENGTH_SHORT).show();
        startPlayer(moved, softwareDecoders, live ? 0 : Math.max(0, player.getCurrentPosition()));
        return true;
    }
    private final android.os.Handler retryHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** The stream's formats as announced by the tracks: the player drops its own when a decoder fails. */
    private androidx.media3.common.Format seenVideo;
    private androidx.media3.common.Format seenAudio;

    /**
     * Builds the player. First with the device's preferred (usually hardware) decoders; when one of
     * them breaks while playing (some phones' HEVC chips do), once more with the platform's own
     * software decoders first (Android's built-in codecs, not FFmpeg), from the same position.
     */
    private void startPlayer(final String url, boolean software, long positionMs) {
        softwareDecoders = software;
        if (player != null) {
            player.release();
            player = null;
        }
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this)
            .setExtensionRendererMode(org.tvshell.iptvnator.flavor.Extras.extensionRendererMode())
            .setEnableDecoderFallback(true);
        if (software) renderers.setMediaCodecSelector(softwareFirstSelector());
        // Providers often redirect http to https (or back) and some refuse unknown clients.
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setUserAgent("VLC/3.0.20 LibVLC/3.0.20");
        // Second retry of a failed read: do not seek to the index at the end of an MKV file. Some
        // providers answer that ranged request with the wrong bytes, which breaks the parser.
        DefaultExtractorsFactory extractors = new DefaultExtractorsFactory();
        if (sourceRetries >= 2) extractors.setMatroskaExtractorFlags(MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES);
        ExoPlayer.Builder builder = new ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(new DefaultMediaSourceFactory(this, extractors).setDataSourceFactory(http));
        androidx.media3.exoplayer.LoadControl buffer = PlayerBuffer.loadControl(live);
        if (buffer != null) builder.setLoadControl(buffer);
        player = builder.build();
        if (!live && new org.tvshell.iptvnator.Prefs(this).englishAudio()) AudioPick.preferEnglish(player);
        player.addListener(new Player.Listener() {
            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                // The controls shown while the stream was still starting can stay up for good (their own timer only
                // starts when playing is already true). Once it plays, hide them unless the remote was used just now.
                autoHideHandler.removeCallbacksAndMessages(null);
                if (!isPlaying) return;
                autoHideHandler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (view == null || player == null || !player.isPlaying()) return;
                        if (android.os.SystemClock.uptimeMillis() - lastKeyAtMs < 3500) {
                            autoHideHandler.postDelayed(this, 1000);
                            return;
                        }
                        if (view.isControllerFullyVisible()) view.hideController();
                    }
                }, 4000);
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                boolean decoderFailure = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
                    || error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                    || error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES;
                if (decoderFailure && !softwareDecoders && player != null) {
                    startPlayer(url, true, Math.max(0, player.getCurrentPosition()));
                    return;
                }
                boolean sourceFailure = error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                    || error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                    || error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                    || error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                    || error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT;
                if (sourceFailure && sourceRetries < MAX_SOURCE_RETRIES && player != null) {
                    // A provider that limits connections or answers a seek wrongly often succeeds on
                    // a fresh connection a moment later.
                    sourceRetries++;
                    final long resumeAt = Math.max(0, player.getCurrentPosition());
                    final boolean software = softwareDecoders;
                    retryHandler.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (!isFinishing()) startPlayer(url, software, resumeAt);
                        }
                    }, 2000);
                    return;
                }
                // Out of tries on this server: a login with a backup moves to the other server.
                if (switchServer(url)) return;
                showError(error);
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                stallHandler.removeCallbacksAndMessages(null);
                if (state == Player.STATE_ENDED && !live && !queue.isEmpty()) {
                    // Not from inside the player's own callback: it is replaced.
                    nextHandler.post(new Runnable() {
                        @Override public void run() { playNext(); }
                    });
                    return;
                }
                if (state != Player.STATE_BUFFERING) return;
                // Frozen: still waiting for data after a while.
                stallHandler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || player == null) return;
                        if (player.getPlaybackState() == Player.STATE_BUFFERING && player.getPlayWhenReady()) switchServer(url);
                    }
                }, STALL_MS);
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                boolean audioPresent = false;
                boolean audioPlayable = false;
                for (Tracks.Group group : tracks.getGroups()) {
                    if (group.length > 0 && group.getType() == C.TRACK_TYPE_VIDEO) seenVideo = group.getTrackFormat(0);
                    if (group.length > 0 && group.getType() == C.TRACK_TYPE_AUDIO && seenAudio == null) seenAudio = group.getTrackFormat(0);
                    if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                    audioPresent = true;
                    if (group.isSupported()) audioPlayable = true;
                }
                if (audioPresent && !audioPlayable) {
                    Toast.makeText(getApplicationContext(), R.string.native_player_no_audio, Toast.LENGTH_LONG).show();
                }
            }
        });
        view.setPlayer(player);
        player.setMediaItem(MediaItem.fromUri(Uri.parse(url)));
        if (positionMs > 0) player.seekTo(positionMs);
        player.setPlayWhenReady(true);
        player.prepare();
    }

    /** The device's decoders with the software ones (no dedicated chip) tried first. */
    private static MediaCodecSelector softwareFirstSelector() {
        return new MediaCodecSelector() {
            @Override
            public List<MediaCodecInfo> getDecoderInfos(String mimeType, boolean requiresSecureDecoder,
                                                        boolean requiresTunnelingDecoder)
                throws MediaCodecUtil.DecoderQueryException {
                List<MediaCodecInfo> all = new ArrayList<MediaCodecInfo>(
                    MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder));
                List<MediaCodecInfo> ordered = new ArrayList<MediaCodecInfo>(all.size());
                for (MediaCodecInfo info : all) if (!info.hardwareAccelerated) ordered.add(info);
                for (MediaCodecInfo info : all) if (info.hardwareAccelerated) ordered.add(info);
                return ordered;
            }
        };
    }

    /** The reason on screen until dismissed (a toast is cut to one line on many devices). */
    private void showError(PlaybackException error) {
        if (isFinishing()) return;
        StringBuilder detail = new StringBuilder(error.getErrorCodeName());
        Throwable cause = error.getCause();
        int depth = 0;
        while (cause != null && depth++ < 3) {
            detail.append("\n").append(cause.getClass().getSimpleName());
            if (cause.getMessage() != null) detail.append(": ").append(cause.getMessage());
            cause = cause.getCause();
        }
        androidx.media3.common.Format video = seenVideo != null ? seenVideo : (player == null ? null : player.getVideoFormat());
        if (video != null) {
            detail.append("\n\nVideo: ").append(video.sampleMimeType)
                .append(" ").append(video.codecs)
                .append(" ").append(video.width).append("x").append(video.height)
                .append(" ").append(video.frameRate > 0 ? Math.round(video.frameRate) + "fps" : "")
                .append(video.colorInfo == null ? "" : " " + video.colorInfo);
        }
        androidx.media3.common.Format audio = seenAudio != null ? seenAudio : (player == null ? null : player.getAudioFormat());
        if (audio != null) detail.append("\nAudio: ").append(audio.sampleMimeType).append(" ").append(audio.channelCount).append("ch");
        if (softwareDecoders) detail.append("\n(software decoder tried)");
        if (sourceRetries > 0) detail.append("\n(reading the stream was retried ").append(sourceRetries).append(sourceRetries == 1 ? " time)" : " times)");
        if (detail.length() > 900) detail.setLength(900);
        final String url = getIntent().getStringExtra(EXTRA_URL);
        final String title = getIntent().getStringExtra(EXTRA_TITLE);
        new android.app.AlertDialog.Builder(this)
            .setTitle(R.string.native_player_error)
            .setMessage(detail.toString())
            .setPositiveButton(R.string.native_player_try_other, new android.content.DialogInterface.OnClickListener() {
                @Override
                public void onClick(android.content.DialogInterface dialog, int which) {
                    ExternalPlayer.open(NativePlayerActivity.this, url, title, ExternalPlayer.CHOOSER);
                    finish();
                }
            })
            .setNegativeButton(R.string.external_prompt_cancel, new android.content.DialogInterface.OnClickListener() {
                @Override
                public void onClick(android.content.DialogInterface dialog, int which) {
                    finish();
                }
            })
            .setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
                @Override
                public void onCancel(android.content.DialogInterface dialog) {
                    finish();
                }
            })
            .show();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        lastKeyAtMs = android.os.SystemClock.uptimeMillis();
        if (!live && player != null && event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0) {
            // Where the picture really was when Back was pressed.
            backKeyPosMs = Math.max(0, player.getCurrentPosition());
            backKeyAtMs = android.os.SystemClock.uptimeMillis();
        }
        if (nextButton != null && event.getAction() == KeyEvent.ACTION_DOWN && (nextState == 1 || nextState == 2)
                && event.getKeyCode() != KeyEvent.KEYCODE_BACK) {
            // The remote was used: the button comes back and stays. A direction or OK key only brings it
            // back (and puts the highlight on it), so one press never starts the next episode by surprise.
            boolean wasFaded = nextState == 2;
            nextHandler.removeCallbacks(nextFade);
            nextState = 3;
            revealNext();
            int key = event.getKeyCode();
            boolean navigation = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN
                || key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT;
            if (navigation && wasFaded) {
                nextButton.requestFocus();
                return true;
            }
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_MENU && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0 && new org.tvshell.iptvnator.Prefs(this).dualStream()
                && startDual()) {
            return true;
        }
        if (live && event.getKeyCode() == KeyEvent.KEYCODE_BACK && getIntent().getBooleanExtra(EXTRA_CAN_LAST, false)) {
            // Hold Back: the channel watched before. A short press still leaves, as it always did.
            // Only a press that STARTED in this screen counts: when the swap opens the next player the finger is
            // still on the button, and its repeats and its release reach the new screen too (that made it flip back
            // and forth, and the release would have left the new channel).
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    backDownAt = android.os.SystemClock.uptimeMillis();
                    backHoldDone = false;
                    return true;
                }
                if (backDownAt != 0 && !backHoldDone
                        && android.os.SystemClock.uptimeMillis() - backDownAt >= HOLD_BACK_MS) {
                    backHoldDone = true;
                    pendingLast = true;
                    finish();
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                boolean ours = backDownAt != 0;
                boolean held = backHoldDone;
                backDownAt = 0;
                backHoldDone = false;
                if (ours && !held) finish(); // a short press: leave
                return true;
            }
        }
        if (live && view != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            int keyCode = event.getKeyCode();
            boolean controls = view.isControllerFullyVisible();
            // Channel keys always change channel; up/down do too while the controls are hidden.
            int zap = 0;
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP) zap = 1;
            else if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) zap = -1;
            else if (!controls && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) zap = 1;
            else if (!controls && keyCode == KeyEvent.KEYCODE_DPAD_UP) zap = -1;
            if (zap != 0) {
                pendingZap = zap;
                finish();
                return true;
            }
        }
        if (view != null && player != null && event.getAction() == KeyEvent.ACTION_DOWN) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (!live && !view.isControllerFullyVisible()) {
                        player.seekBack();
                        return true;
                    }
                    break;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (!live && !view.isControllerFullyVisible()) {
                        player.seekForward();
                        return true;
                    }
                    break;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    if (!view.isControllerFullyVisible()) {
                        view.showController();
                        return true;
                    }
                    break;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** This stream becomes the left screen of a dual screen, and the two-box screen opens for the right one. */
    private boolean startDual() {
        String current = getIntent().getStringExtra(EXTRA_URL);
        if (current == null || current.isEmpty()) return false;
        DualStream.useAsFirst(this, current, getIntent().getStringExtra(EXTRA_TITLE));
        finish();
        return true;
    }

    /** Keep where a movie or episode stopped (a finished one counts as the whole length). */
    private void remember() {
        remember(false);
    }

    private void remember(boolean finished) {
        String currentUrl = getIntent().getStringExtra(EXTRA_URL);
        if (live || player == null || currentUrl == null) return;
        long duration = player.getDuration();
        if (duration < 0) duration = 0;
        long now = Math.max(0, player.getCurrentPosition());
        long position = (finished || player.getPlaybackState() == Player.STATE_ENDED) && duration > 0
                ? duration : now;
        // Back was pressed a moment ago: that is the position the viewer left at, whatever the player says after it stopped.
        boolean fromKey = !finished && backKeyPosMs > 0 && android.os.SystemClock.uptimeMillis() - backKeyAtMs < 5000
                && player.getPlaybackState() != Player.STATE_ENDED;
        if (fromKey) position = backKeyPosMs;
        closeDebug = "key " + (backKeyPosMs / 1000) + "s, player " + (now / 1000) + "s, used " + (position / 1000) + "s";
        report(currentUrl, position, duration);
    }

    /**
     * The position is kept here, not in onStop/onDestroy: when this screen closes Android resumes the page's screen
     * (which asks for the reports) BEFORE this one is stopped, so a report made later reached the page a visit late.
     */
    @Override
    protected void onPause() {
        remember();
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    @Override
    protected void onDestroy() {
        retryHandler.removeCallbacksAndMessages(null);
        stallHandler.removeCallbacksAndMessages(null);
        nextHandler.removeCallbacksAndMessages(null);
        autoHideHandler.removeCallbacksAndMessages(null);
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }
}
