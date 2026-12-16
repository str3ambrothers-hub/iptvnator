package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import org.tvshell.iptvnator.Prefs;
import org.tvshell.iptvnator.R;
import org.tvshell.iptvnator.ShellApp;
import org.tvshell.iptvnator.server.TvShellServer;

import java.util.List;

/** The shell's settings: layout width, external player, data reset, diagnostics. D-pad friendly. */
public class SettingsActivity extends Activity {

    /** Set when the web app data was wiped, so the main screen reloads. */
    static boolean dataCleared;

    private Prefs prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        setContentView(R.layout.activity_settings);

        // Layout width
        RadioGroup widthGroup = findViewById(R.id.width_group);
        int width = prefs.layoutWidth();
        ((RadioButton) findViewById(width == 640 ? R.id.width_640 : width == 800 ? R.id.width_800 : width == 960 ? R.id.width_960 : width == 1600 ? R.id.width_1600 : R.id.width_1280)).setChecked(true);
        widthGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                prefs.setLayoutWidth(checkedId == R.id.width_640 ? 640 : checkedId == R.id.width_800 ? 800 : checkedId == R.id.width_960 ? 960 : checkedId == R.id.width_1600 ? 1600 : 1280);
            }
        });

        // External player on playback error
        CheckBox prompt = findViewById(R.id.prompt_external);
        prompt.setChecked(prefs.promptExternalOnError());
        prompt.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setPromptExternalOnError(isChecked);
            }
        });

        // Preferred external player
        final RadioGroup playerGroup = findViewById(R.id.player_group);
        RadioButton builtin = new RadioButton(this);
        builtin.setText(R.string.player_builtin);
        builtin.setTag("");
        playerGroup.addView(builtin);
        RadioButton chooser = new RadioButton(this);
        chooser.setText(R.string.player_system_chooser);
        chooser.setTag(ExternalPlayer.CHOOSER);
        playerGroup.addView(chooser);
        String preferred = prefs.externalPlayerPackage();
        boolean matched = false;
        List<ExternalPlayer.Candidate> players = ExternalPlayer.installedPlayers(this);
        for (ExternalPlayer.Candidate candidate : players) {
            RadioButton button = new RadioButton(this);
            button.setText(candidate.label + "  (" + candidate.packageName + ")");
            button.setTag(candidate.packageName);
            playerGroup.addView(button);
            if (candidate.packageName.equals(preferred)) {
                button.setChecked(true);
                matched = true;
            }
        }
        if (ExternalPlayer.CHOOSER.equals(preferred)) {
            chooser.setChecked(true);
        } else if (!matched) {
            builtin.setChecked(true);
        }
        if (players.isEmpty()) {
            findViewById(R.id.player_hint).setVisibility(View.VISIBLE);
        }
        playerGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                View checked = group.findViewById(checkedId);
                prefs.setExternalPlayerPackage(checked == null ? null : (String) checked.getTag());
            }
        });

        CheckBox nativeLiveGrid = findViewById(R.id.native_live_grid);
        nativeLiveGrid.setChecked(prefs.nativeLiveGrid());
        nativeLiveGrid.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setNativeLiveGrid(isChecked);
            }
        });

        CheckBox previewOk = findViewById(R.id.native_live_preview_ok);
        previewOk.setChecked(prefs.livePreviewOnOk());
        previewOk.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setLivePreviewOnOk(isChecked);
            }
        });

        CheckBox hideCategories = findViewById(R.id.native_live_hide_categories);
        hideCategories.setChecked(prefs.liveHideCategories());
        hideCategories.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setLiveHideCategories(isChecked);
            }
        });

        CheckBox clock12 = findViewById(R.id.native_live_clock12);
        clock12.setChecked(prefs.liveClock12());
        clock12.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setLiveClock12(isChecked);
            }
        });

        CheckBox lastChannel = findViewById(R.id.native_live_last_channel);
        lastChannel.setChecked(prefs.liveLastChannel());
        lastChannel.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setLiveLastChannel(isChecked);
            }
        });

        // App updates
        CheckBox updateCheck = findViewById(R.id.update_check);
        updateCheck.setChecked(prefs.updateCheck());
        updateCheck.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setUpdateCheck(isChecked);
            }
        });
        CheckBox englishAudio = findViewById(R.id.english_audio);
        englishAudio.setChecked(prefs.englishAudio());
        englishAudio.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setEnglishAudio(isChecked);
            }
        });
        // Phone app only: convert DTS sound while casting (the TV app does not cast).
        CheckBox castConvert = findViewById(R.id.cast_convert_sound);
        castConvert.setVisibility(org.tvshell.iptvnator.flavor.Extras.isPhone() ? View.VISIBLE : View.GONE);
        castConvert.setChecked(prefs.castConvertSound());
        castConvert.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setCastConvertSound(isChecked);
            }
        });
        CheckBox dualStream = findViewById(R.id.dual_stream);
        dualStream.setChecked(prefs.dualStream());
        dualStream.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setDualStream(isChecked);
            }
        });
        ((TextView) findViewById(R.id.update_status)).setText(UpdateFlow.installedText(this));
        if (getIntent().getBooleanExtra(UpdateFlow.EXTRA_INSTALL_NOW, false)) {
            getIntent().removeExtra(UpdateFlow.EXTRA_INSTALL_NOW);
            UpdateFlow.start(this, true, true);
        }
        findViewById(R.id.licences).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new android.app.AlertDialog.Builder(SettingsActivity.this)
                        .setTitle(R.string.licence_title)
                        .setMessage(R.string.licence_text)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            }
        });
        findViewById(R.id.update_now).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                UpdateFlow.start(SettingsActivity.this, true);
            }
        });

        // Remote debugging
        CheckBox debug = findViewById(R.id.web_debug);
        debug.setChecked(prefs.webDebug());
        debug.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.setWebDebug(isChecked);
                try {
                    WebView.setWebContentsDebuggingEnabled(isChecked);
                } catch (RuntimeException e) {
                    // The system WebView is missing or being updated: applied at the next start.
                }
            }
        });

        // Reset
        Button reset = findViewById(R.id.reset_data);
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmReset();
            }
        });

        Button done = findViewById(R.id.done);
        done.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        ((TextView) findViewById(R.id.diagnostics)).setText(diagnostics());
        done.requestFocus();
    }

    private void confirmReset() {
        new AlertDialog.Builder(this)
            .setTitle(R.string.reset_title)
            .setMessage(R.string.reset_message)
            .setPositiveButton(R.string.reset_confirm, new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    try {
                        WebStorage.getInstance().deleteAllData();
                        CookieManager.getInstance().removeAllCookies(null);
                        CookieManager.getInstance().flush();
                    } catch (RuntimeException e) { // the system WebView is missing or being updated
                        Toast.makeText(SettingsActivity.this, R.string.webview_unavailable, Toast.LENGTH_LONG).show();
                        return;
                    }
                    dataCleared = true;
                    Toast.makeText(SettingsActivity.this, R.string.reset_done, Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton(R.string.external_prompt_cancel, null)
            .show();
    }

    private String diagnostics() {
        String ua = "";
        String chrome = "?";
        String webViewPackage = "";
        try {
            ua = WebSettings.getDefaultUserAgent(this);
            int at = ua.indexOf("Chrome/");
            if (at >= 0) {
                int end = ua.indexOf(' ', at);
                chrome = ua.substring(at + 7, end > 0 ? end : ua.length());
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.content.pm.PackageInfo info = WebView.getCurrentWebViewPackage();
                if (info != null) webViewPackage = info.packageName + " " + info.versionName;
            }
        } catch (RuntimeException e) {
            // The system WebView is missing, disabled or being updated: the rest still helps.
            webViewPackage = "unavailable (" + e.getClass().getSimpleName() + ")";
        }
        TvShellServer server = ShellApp.currentServer();
        String port = server == null ? "-" : String.valueOf(server.port());
        if (server != null && ShellApp.onFallbackPort()) port += " (temporary, saved data on " + prefs.serverPort() + ")";
        return getString(R.string.diagnostics, chrome, webViewPackage, Build.MODEL, Build.VERSION.RELEASE,
            port, MainActivity.screenInfo(this) + ", layout " + prefs.layoutWidth()) + "\n" + ua;
    }
}
