package org.tvshell.iptvnator.flavor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Build;
import android.widget.Toast;

import org.tvshell.iptvnator.cast.UpnpCast;
import org.tvshell.iptvnator.server.CastService;

import java.util.List;

/** Lists the TVs on the Wi-Fi and sends the stream to the one picked (phone build only). */
final class CastDialog {
    private CastDialog() {}

    /** @param audioCodec the playing sound's codec ("dts"...) when known, else null (the file is then checked). */
    static void show(final Activity activity, final String url, final String title, final String audioCodec,
            final Runnable onSent) {
        if (url == null) return;
        // Android 13+: the "casting" notification (with its Stop button) needs this permission; asked once.
        if (Build.VERSION.SDK_INT >= 33
            && activity.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 77);
        }
        Toast.makeText(activity, "Looking for TVs…", Toast.LENGTH_SHORT).show();
        final CastService service = CastService.get(activity);
        new Thread(new Runnable() {
            @Override public void run() {
                final List<UpnpCast.Renderer> found = service.find();
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (activity.isFinishing()) return;
                        if (found.isEmpty()) {
                            Toast.makeText(activity,
                                "No TVs found. Same Wi-Fi as the phone, and the TV on?", Toast.LENGTH_LONG).show();
                            return;
                        }
                        String[] names = new String[found.size()];
                        for (int i = 0; i < names.length; i++) names[i] = found.get(i).name;
                        new AlertDialog.Builder(activity)
                            .setTitle("Cast to a TV")
                            .setItems(names, new DialogInterface.OnClickListener() {
                                @Override public void onClick(DialogInterface d, int which) {
                                    sendToTv(activity, service, found.get(which), url, title, audioCodec, onSent);
                                }
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                    }
                });
            }
        }, "cast-find").start();
    }

    private static void sendToTv(final Activity activity, final CastService service, final UpnpCast.Renderer tv,
            final String url, final String title, final String audioCodec, final Runnable onSent) {
        Toast.makeText(activity, "Sending to " + tv.name + "…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override public void run() {
                final String error = service.playOn(tv, url, title, audioCodec);
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (error != null) {
                            Toast.makeText(activity, error, Toast.LENGTH_LONG).show();
                            return;
                        }
                        Toast.makeText(activity, "Playing on " + tv.name, Toast.LENGTH_LONG).show();
                        onSent.run();
                    }
                });
            }
        }, "cast-send").start();
    }
}
