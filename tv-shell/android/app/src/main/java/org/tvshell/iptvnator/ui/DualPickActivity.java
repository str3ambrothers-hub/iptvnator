package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The "Dual screen" entry in the left menu: two big boxes, left and right. Choosing a box sends you back to
 * browse; whatever you play next fills that box instead of starting (see {@link DualStream}). When both are
 * filled the two streams start side by side. Large type on purpose (older viewers).
 */
public class DualPickActivity extends Activity {

    private Button[] boxes = new Button[2];
    private Button start;
    private Button sound;
    private Button layout;
    private LinearLayout row;

    private static StateListDrawable background(int idle) {
        StateListDrawable bg = new StateListDrawable();
        int[][] lit = {{android.R.attr.state_focused}, {android.R.attr.state_hovered}, {android.R.attr.state_pressed}};
        for (int[] state : lit) {
            GradientDrawable on = new GradientDrawable();
            on.setColor(0xFF2F6FED);
            on.setStroke(6, Color.WHITE);
            on.setCornerRadius(16);
            bg.addState(state, on);
        }
        GradientDrawable off = new GradientDrawable();
        off.setColor(idle);
        off.setStroke(3, 0x66FFFFFF);
        off.setCornerRadius(16);
        bg.addState(new int[0], off);
        return bg;
    }

    private Button button(String text, int size, int idle) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(size);
        b.setBackground(background(idle));
        b.setFocusable(true);
        return b;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DualStream.cancelPicking(); // coming back here ends any half-done pick
        float d = getResources().getDisplayMetrics().density;
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xFF101418);
        page.setPadding((int) (40 * d), (int) (14 * d), (int) (40 * d), (int) (14 * d));

        TextView title = new TextView(this);
        title.setText("Dual screen");
        title.setTextColor(Color.WHITE);
        title.setTextSize(28);
        page.addView(title, new LinearLayout.LayoutParams(-1, -2));
        TextView hint = new TextView(this);
        hint.setText("Choose a screen, then find a channel, movie or episode and play it. Do the same for the other screen. When both are set they start together.");
        hint.setTextColor(0xFFB8C0CC);
        hint.setTextSize(16);
        hint.setPadding(0, (int) (4 * d), 0, (int) (10 * d));
        page.addView(hint, new LinearLayout.LayoutParams(-1, -2));

        row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false); // otherwise the box with different text sits lower than its neighbour
        for (int i = 0; i < 2; i++) {
            final int side = i;
            boxes[i] = button("", 26, 0xFF1B222B);
            boxes[i].setGravity(Gravity.CENTER);
            boxes[i].setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    DualStream.startPicking(DualPickActivity.this, side);
                    finish();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, (int) (200 * d), 1f);
            lp.setMargins((int) (8 * d), 0, (int) (8 * d), 0);
            row.addView(boxes[i], lp);
        }
        page.addView(row, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_HORIZONTAL);
        actions.setPadding(0, (int) (14 * d), 0, 0);
        start = button("Start both", 22, 0xFF1F6B3A);
        start.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!DualStream.slotsFull()) return;
                startActivity(DualStreamActivity.intent(DualPickActivity.this,
                    new String[] {DualStream.slotUrl(0), DualStream.slotUrl(1)},
                    new String[] {DualStream.slotTitle(0), DualStream.slotTitle(1)}, 0));
                finish();
            }
        });
        sound = button("", 22, 0xFF1B222B);
        sound.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (DualStream.headphones(DualPickActivity.this) == null) {
                    android.widget.Toast.makeText(DualPickActivity.this,
                        "No headphones or Bluetooth speaker connected. Pair one in the Fire TV's own settings (Controllers & Bluetooth Devices), then try again.",
                        android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                DualStream.cyclePrivateSide();
                refresh();
            }
        });
        layout = button("", 22, 0xFF1B222B);
        layout.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                org.tvshell.iptvnator.Prefs p = new org.tvshell.iptvnator.Prefs(DualPickActivity.this);
                p.setDualStacked(!p.dualStacked());
                refresh();
            }
        });
        Button clear = button("Clear both", 22, 0xFF1B222B);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                DualStream.clearSlots();
                refresh();
            }
        });
        Button close = button("Close", 22, 0xFF1B222B);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        LinearLayout options = new LinearLayout(this);
        options.setOrientation(LinearLayout.HORIZONTAL);
        options.setGravity(Gravity.CENTER_HORIZONTAL);
        options.setPadding(0, (int) (12 * d), 0, 0);
        Button[][] groups = {{start, clear, close}, {layout, sound}};
        for (int g = 0; g < groups.length; g++) {
            for (Button b : groups[g]) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, (int) (64 * d));
                lp.setMargins((int) (8 * d), 0, (int) (8 * d), 0);
                b.setPadding((int) (28 * d), 0, (int) (28 * d), 0);
                (g == 0 ? actions : options).addView(b, lp);
            }
        }
        page.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        page.addView(options, new LinearLayout.LayoutParams(-1, -2));
        // Scrolls when the screen is short (stacked boxes plus two rows of buttons): nothing runs off the bottom.
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF101418);
        scroll.addView(page, new android.widget.FrameLayout.LayoutParams(-1, -2));
        setContentView(scroll);
        refresh();
        boxes[DualStream.slotUrl(0) != null && DualStream.slotUrl(1) == null ? 1 : 0].requestFocus();
    }

    private void refresh() {
        boolean stacked = new org.tvshell.iptvnator.Prefs(this).dualStacked();
        String[] names = stacked ? new String[] {"Top screen", "Bottom screen"} : new String[] {"Left screen", "Right screen"};
        row.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        float d = getResources().getDisplayMetrics().density;
        for (int i = 0; i < 2; i++) {
            LinearLayout.LayoutParams lp = stacked
                ? new LinearLayout.LayoutParams(-1, (int) (72 * d))
                : new LinearLayout.LayoutParams(0, (int) (170 * d), 1f);
            lp.setMargins((int) (8 * d), (int) (stacked ? 4 * d : 0), (int) (8 * d), (int) (stacked ? 4 * d : 0));
            boxes[i].setLayoutParams(lp);
            boxes[i].setTextSize(stacked ? 22 : 26);
        }
        layout.setText("Layout: " + (stacked ? "one above the other" : "side by side"));
        for (int i = 0; i < 2; i++) {
            String url = DualStream.slotUrl(i);
            String t = DualStream.slotTitle(i);
            String detail = url == null ? "Empty \u2013 press OK to choose"
                : (t == null || t.isEmpty() ? "Ready" : t) + " (OK to change)";
            // One line when stacked (the boxes are short); a block when side by side.
            boxes[i].setText(stacked ? names[i] + ":  " + detail : names[i] + "\n\n" + detail.replace(" \u2013 ", "\n").replace(" (OK", "\n(OK"));
        }
        android.media.AudioDeviceInfo phones = DualStream.headphones(this);
        int side = DualStream.privateSide();
        String label = phones == null ? "Headphones: none connected"
            : side < 0 ? "Sound: from the screen you highlight"
            : "Headphones: " + DualStream.sideName(this, side) + " screen (" + phones.getProductName() + ")";
        sound.setText(label);
        boolean full = DualStream.slotsFull();
        start.setEnabled(full);
        start.setAlpha(full ? 1f : 0.4f);
    }
}
