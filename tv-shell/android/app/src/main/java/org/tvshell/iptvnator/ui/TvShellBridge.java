package org.tvshell.iptvnator.ui;

import android.util.Log;

import org.tvshell.iptvnator.ShellApp;
import org.tvshell.iptvnator.backend.Json;

import java.util.List;

/** Dispatches messages from the trusted main frame on the UI thread. */
final class TvShellBridge {
    private final MainActivity activity;

    TvShellBridge(MainActivity activity) {
        this.activity = activity;
    }

    void receive(String message) {
        if (message == null || message.length() > 64 * 1024) return;
        Object parsed;
        try {
            parsed = Json.parse(message);
        } catch (Json.JsonException | NumberFormatException ignored) {
            return;
        }
        if (!(parsed instanceof List<?>)) return;
        List<?> args = (List<?>) parsed;
        String command = stringAt(args, 0);
        if (command == null) return;
        switch (command) {
            case "onReady":
                Log.i(ShellApp.TAG, "web app ready");
                activity.onWebAppReady();
                break;
            case "openExternal":
            case "onUrlCopied":
            case "onPlaybackError":
                String url = stringAt(args, 1);
                String title = stringAt(args, 2);
                if (url == null || title == null) return;
                if (command.equals("openExternal")) activity.openExternal(url, title);
                else activity.offerExternal(url, title, command.equals("onPlaybackError"));
                break;
            case "onSilentPlayback":
                String silentUrl = stringAt(args, 1);
                String silentTitle = stringAt(args, 2);
                if (silentUrl == null || silentTitle == null) return;
                String queued = stringAt(args, 4);
                activity.offerForSilence(silentUrl, silentTitle, Math.round(numberAt(args, 3) * 1000),
                    queued == null || queued.isEmpty() ? null : queued.split("\\n"));
                break;
            case "previewStart":
                String previewUrl = stringAt(args, 1);
                if (previewUrl == null || args.size() < 6) return;
                activity.previewStart(previewUrl, numberAt(args, 2), numberAt(args, 3), numberAt(args, 4), numberAt(args, 5), numberAt(args, 6));
                break;
            case "setServers":
                ServerPair.set(stringAt(args, 1), stringAt(args, 2));
                break;
            case "setBuffer":
                PlayerBuffer.set(stringAt(args, 1));
                break;
            case "setMovieSound":
                MovieSound.set(stringAt(args, 1));
                break;
            case "previewStop":
                activity.previewStop();
                break;
            case "setKeepScreenOn":
                if (args.size() > 1 && args.get(1) instanceof Boolean) {
                    activity.setKeepScreenOn((Boolean) args.get(1));
                }
                break;
            case "exitApp":
                activity.finishAffinity();
                break;
            case "showExitHint":
                activity.showExitHint();
                break;
            case "toast":
                String text = stringAt(args, 1);
                if (text != null) activity.toast(text);
                break;
            case "showKeyboard":
                activity.showKeyboard();
                break;
            case "hideKeyboard":
                activity.hideKeyboard();
                break;
            case "openNativeLive":
                activity.openNativeLive();
                break;
            case "openDual":
                activity.openDual();
                break;
            case "openSettings":
                activity.openSettings();
                break;
            case "checkUpdate":
                activity.checkForUpdate();
                break;
            case "setAutoUpdate":
                if (args.size() > 1 && args.get(1) instanceof Boolean) {
                    activity.setAutoUpdate((Boolean) args.get(1));
                }
                break;
            case "setLayoutWidth":
                activity.applyLayoutWidth((int) Math.round(numberAt(args, 1)));
                break;
        }
    }

    private static double numberAt(List<?> args, int index) {
        return index < args.size() && args.get(index) instanceof Number ? ((Number) args.get(index)).doubleValue() : 0;
    }

    private static String stringAt(List<?> args, int index) {
        return index < args.size() && args.get(index) instanceof String ? (String) args.get(index) : null;
    }
}
