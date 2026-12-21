package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.tvshell.iptvnator.BuildConfig;
import org.tvshell.iptvnator.Prefs;
import org.tvshell.iptvnator.backend.UpdateInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * "Update" without re-typing the download link: reads the small note published next to the newest build
 * (BuildConfig.UPDATE_INFO_URL), and when it names a newer build, downloads that APK from the project's own
 * release address and hands it to Android's installer. Nothing is installed without the person's say-so:
 * the dialog asks first and Android's own installer screen asks again.
 */
final class UpdateFlow {
    private static final String TRUSTED_PREFIX = "https://github.com/str3ambrothers-hub/iptvnator/releases/download/";
    private static final long QUIET_INTERVAL_MS = 15L * 60 * 1000;
    private static final long SNOOZE_MS = 6L * 60 * 60 * 1000;
    private static final java.util.concurrent.atomic.AtomicBoolean CHECKING = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UpdateFlow() {}

    static long installedCode(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    static String installedText(Context c) {
        long code = installedCode(c);
        if (code <= 1) return "This build has no date (a test build).";
        return "Installed build: " + UpdateInfo.buildDate(code);
    }

    /** Whenever the app comes to the front: at most every 15 minutes, silent unless something newer exists. */
    static void startQuiet(Activity a) {
        Prefs prefs = new Prefs(a);
        if (!prefs.updateCheck()) return;
        long now = System.currentTimeMillis();
        if (now - prefs.updateCheckedAt() < QUIET_INTERVAL_MS) return;
        prefs.setUpdateCheckedAt(now);
        start(a, false);
    }

    /** Set on the Settings screen's intent: look for the update and go straight to downloading it. */
    static final String EXTRA_INSTALL_NOW = "installNow";

    /** {@code verbose}: also say "you are up to date" and report problems (the Settings button). */
    static void start(final Activity a, final boolean verbose) {
        start(a, verbose, false);
    }

    /** {@code installNow}: no question, download and install a newer build at once (the user already said yes). */
    static void start(final Activity a, final boolean verbose, final boolean installNow) {
        if (CHECKING.getAndSet(true)) return;
        if (verbose) toast(a, "Checking for updates…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String body;
                try {
                    body = fetchText(BuildConfig.UPDATE_INFO_URL);
                } catch (Exception e) {
                    CHECKING.set(false);
                    new Prefs(a).setUpdateCheckedAt(0); // could not look: try again next time
                    if (verbose) toast(a, "Could not reach the update server. Check the internet connection.");
                    return;
                }
                final UpdateInfo info = UpdateInfo.parse(body, TRUSTED_PREFIX);
                if (info == null) {
                    CHECKING.set(false);
                    if (verbose) toast(a, "The update information could not be read.");
                    return;
                }
                if (!info.isNewerThan(installedCode(a))) {
                    CHECKING.set(false);
                    if (verbose) toast(a, "You already have the newest version.");
                    return;
                }
                Prefs p = new Prefs(a);
                boolean snoozed = !verbose && p.updateSnoozedCode() == info.versionCode
                        && System.currentTimeMillis() - p.updateSnoozedAt() < SNOOZE_MS;
                CHECKING.set(false);
                if (snoozed) return;
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        if (a.isFinishing()) return;
                        if (installNow) download(a, info);
                        else offer(a, info);
                    }
                });
            }
        }, "update-check").start();
    }

    private static void offer(final Activity a, final UpdateInfo info) {
        new AlertDialog.Builder(a)
                .setTitle("Update available")
                .setMessage("A newer version is ready (" + UpdateInfo.buildDate(info.versionCode) + ").\n\nDownload and install it now?")
                .setPositiveButton("Update", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        // The download and install run from the Settings screen: that is the way that has always worked
                        // from the Settings button, while the same steps started from the main screen did nothing visible.
                        toast(a, "Downloading the update\u2026");
                        try {
                            a.startActivity(new Intent(a, SettingsActivity.class).putExtra(EXTRA_INSTALL_NOW, true));
                        } catch (RuntimeException e) {
                            download(a, info);
                        }
                    }
                })
                .setNegativeButton("Later", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        new Prefs(a).snoozeUpdate(info.versionCode, System.currentTimeMillis());
                    }
                })
                .show();
    }

    private static void download(final Activity a, final UpdateInfo info) {
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(a)
                    .setTitle("Allow installing")
                    .setMessage("Android needs your permission once before this app can install its own updates. "
                            + "On the next screen, switch \"Allow from this source\" on, then press Back and choose Update again.")
                    .setPositiveButton("Open settings", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            try {
                                a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + a.getPackageName())));
                            } catch (Exception e) {
                                toast(a, "Open Android settings and allow this app to install apps.");
                            }
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        final ProgressDialog progress = new ProgressDialog(a);
        progress.setTitle("Downloading update");
        progress.setMessage("Please wait…");
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setIndeterminate(true);
        progress.setCancelable(false);
        progress.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File dir = new File(a.getCacheDir(), "updates");
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("no cache folder");
                    final File apk = new File(dir, "update.apk");
                    downloadTo(info.apkUrl, apk, progress, a);
                    PackageInfo got = a.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                    if (got == null || !a.getPackageName().equals(got.packageName)) {
                        throw new Exception("the downloaded file is not this app");
                    }
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            progress.dismiss();
                            install(a, apk);
                        }
                    });
                } catch (final Exception e) {
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            progress.dismiss();
                            toast(a, "The update could not be downloaded (" + e.getMessage() + "). Try again later.");
                        }
                    });
                }
            }
        }, "update-download").start();
    }

    private static void install(Activity a, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(a, a.getPackageName() + ".updates", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Exception e) {
            toast(a, "Could not start the installer: " + e.getMessage());
        }
    }

    private static String fetchText(String url) throws Exception {
        HttpURLConnection c = open(url);
        try {
            InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 65536) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static void downloadTo(String url, File dest, final ProgressDialog progress, Activity a) throws Exception {
        HttpURLConnection c = open(url);
        try {
            final int total = c.getContentLength();
            InputStream in = c.getInputStream();
            OutputStream out = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[32768];
                long done = 0;
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        final int pct = (int) (done * 100 / total);
                        if (pct != lastPct) {
                            lastPct = pct;
                            MAIN.post(new Runnable() {
                                @Override
                                public void run() {
                                    progress.setIndeterminate(false);
                                    progress.setMax(100);
                                    progress.setProgress(pct);
                                }
                            });
                        }
                    }
                }
            } finally {
                out.close();
                in.close();
            }
            if (total > 0 && dest.length() != total) throw new Exception("incomplete download");
        } finally {
            c.disconnect();
        }
    }

    /** https only; follows redirects (GitHub release links redirect to a storage host) but never leaves https. */
    private static HttpURLConnection open(String url) throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            if (!current.startsWith("https://")) throw new Exception("not a secure address");
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new Exception("bad redirect");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new Exception("server answered " + code);
            }
            return c;
        }
        throw new Exception("too many redirects");
    }

    private static void toast(final Context c, final String msg) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
            }
        });
    }
}
