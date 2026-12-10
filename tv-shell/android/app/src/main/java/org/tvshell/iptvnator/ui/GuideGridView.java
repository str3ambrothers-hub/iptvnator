package org.tvshell.iptvnator.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;

import org.tvshell.iptvnator.backend.LiveTv;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The programme guide of the native Live TV screen: channels down the left (number, logo, name over up to three
 * lines), the next 12 hours across, one block per programme. One view that draws only what is on screen, so a long
 * channel list costs the same as a short one, and that moves its own selection with the arrow keys:
 * left/right go to the previous/next programme of the channel, up/down to the channel above/below at the same time.
 * The selection and the view's left edge are plain numbers; the rules for moving them are in LiveTv (unit-tested).
 */
final class GuideGridView extends View {

    /** What the view needs from the screen that owns it. */
    interface Host {
        int rowCount();

        LiveTv.Channel channel(int row);

        /** Every kept programme of the channel, oldest first; null when none is known (yet). */
        List<LiveTv.Programme> programmes(LiveTv.Channel channel);

        /** The channel's logo when it is in memory (the host starts fetching it otherwise); null when there is none yet. */
        Bitmap logo(LiveTv.Channel channel);

        /** The selection moved to {@code row} / {@code programme} (null: the row has no programme information). */
        void onSelected(int row, LiveTv.Programme programme);

        /** OK on a block: play the channel of {@code row}. */
        void onOpen(int row);

        /** OK held on a block: add the channel of {@code row} to the favorites, or take it out. */
        void onFavorite(int row);

        boolean isFavorite(LiveTv.Channel channel);

        /** The rows {@code first..last} are on screen: the host loads their programmes. */
        void onRowsShown(int first, int last);
    }

    private static final int BG = 0xFF0B1220;
    private static final int PANEL = 0xFF111B2E;
    private static final int PANEL_ROW = 0xFF1A2740;
    private static final int BLOCK = 0xFF16233A;
    private static final int BLOCK_NOW = 0xFF1E3552;
    private static final int ACCENT = 0xFF7CC4FF;
    private static final int TEXT = 0xFFF5F5F7;
    private static final int DIM = 0xFF9AA7BD;
    private static final int PAST = 0xFF5C6A82;
    private static final long STEP_SEC = 1800;

    private final ClockText clock;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint smallPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private static final long HOLD_MS = 700;
    private boolean okDown, okHeld;
    private final TextPaint starPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint numberPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Rect src = new Rect();
    private final Rect dst = new Rect();
    /** Channel name layouts (up to three lines), built once per channel and width, not on every draw. */
    private final Map<String, StaticLayout> nameLayouts = new HashMap<String, StaticLayout>();

    private Host host;
    private final float density;
    private final int headerH, rowH, chanW, gap;
    private final float pxPerSec;

    private long windowStart;
    private long windowEnd;
    private long viewStart;
    private int topRow;
    private int selRow;
    private LiveTv.Programme selProgramme;
    private long anchorSec;
    private long nowSec = System.currentTimeMillis() / 1000;

    GuideGridView(Context context) {
        super(context);
        clock = new ClockText(new org.tvshell.iptvnator.Prefs(context).liveClock12());
        density = context.getResources().getDisplayMetrics().density;
        headerH = dp(32);
        rowH = dp(56);
        chanW = dp(180);
        gap = dp(2);
        pxPerSec = dp(4) / 60f; // 4 dp per minute: half an hour is 120 dp
        setFocusable(true);
        setFocusableInTouchMode(true);
        titlePaint.setTextSize(sp(15));
        titlePaint.setTypeface(Typeface.DEFAULT_BOLD);
        smallPaint.setTextSize(sp(12));
        namePaint.setTextSize(sp(13));
        namePaint.setTypeface(Typeface.DEFAULT_BOLD);
        namePaint.setColor(TEXT);
        numberPaint.setTextSize(sp(12));
        numberPaint.setColor(DIM);
        starPaint.setTextSize(sp(13));
        starPaint.setColor(0xFFFFC857);
        line.setStrokeWidth(dp(2));
        setWindow(LiveTv.windowStart(nowSec, java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000L));
    }

    private int dp(int value) {
        return (int) (value * density + 0.5f);
    }

    private float sp(int value) {
        return value * density;
    }

    void setHost(Host host) {
        this.host = host;
    }

    /** The first hour shown: the start of the current hour (the screen refreshes this as time goes on). */
    void setWindow(long startSec) {
        windowStart = startSec;
        windowEnd = startSec + LiveTv.WINDOW_SEC;
        viewStart = LiveTv.clampView(viewStart == 0 ? startSec : viewStart, spanSec(), windowStart, windowEnd);
    }

    long windowStart() {
        return windowStart;
    }

    /** "Now" moved on: the red line and the airing block follow. */
    void setNow(long seconds) {
        nowSec = seconds;
        invalidate();
    }

    int selectedRow() {
        return selRow;
    }

    LiveTv.Programme selectedProgramme() {
        return selProgramme;
    }

    /** Rows changed (another category, a search, a refresh): selects {@code row}, on what is airing there now. */
    void reset(int row) {
        nameLayouts.clear();
        int count = host == null ? 0 : host.rowCount();
        selRow = count == 0 ? 0 : Math.max(0, Math.min(count - 1, row));
        topRow = Math.max(0, Math.min(selRow, Math.max(0, count - visibleRows())));
        anchorSec = Math.max(nowSec, windowStart);
        viewStart = LiveTv.clampView(windowStart, spanSec(), windowStart, windowEnd);
        selectAt(selRow, anchorSec, true);
        announceRows();
        invalidate();
    }

    /** Programmes of the selected row arrived: pick the block on at the anchor time if nothing is selected yet. */
    void dataChanged() {
        nameLayouts.clear();
        if (host != null && host.rowCount() > 0) selectAt(selRow, anchorSec, false);
        invalidate();
    }

    /** Names or logos changed but the selection stays. */
    void contentChanged() {
        nameLayouts.clear();
        invalidate();
    }

    private long spanSec() {
        int width = getWidth() - chanW;
        if (width <= 0) width = dp(560);
        return (long) (width / pxPerSec);
    }

    private int visibleRows() {
        int rows = (getHeight() - headerH) / rowH;
        return Math.max(1, rows <= 0 ? 6 : rows);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        nameLayouts.clear();
        viewStart = LiveTv.clampView(viewStart, spanSec(), windowStart, windowEnd);
        announceRows();
    }

    private void announceRows() {
        if (host == null) return;
        int count = host.rowCount();
        if (count == 0) return;
        host.onRowsShown(topRow, Math.min(count - 1, topRow + visibleRows() - 1));
    }

    // ------------------------------------------------------------------ selection
    private List<LiveTv.Programme> rowProgrammes(int row) {
        LiveTv.Channel c = host == null ? null : host.channel(row);
        return c == null ? null : host.programmes(c);
    }

    /** Selects the block of {@code row} that is on at {@code atSec} (or the next one); a row without any selects nothing. */
    private void selectAt(int row, long atSec, boolean keepVisible) {
        selRow = row;
        List<LiveTv.Programme> list = rowProgrammes(row);
        int first = LiveTv.firstInWindow(list, windowStart);
        LiveTv.Programme chosen = null;
        if (list != null && first >= 0) {
            int index = LiveTv.indexAt(list.subList(first, list.size()), atSec);
            if (index >= 0) chosen = list.get(first + index);
        }
        selProgramme = chosen;
        if (chosen != null && keepVisible) {
            viewStart = LiveTv.ensureVisible(viewStart, spanSec(), chosen.startSec, chosen.stopSec, windowStart, windowEnd);
        }
        if (host != null) host.onSelected(row, chosen);
    }

    private void rememberAnchor() {
        if (selProgramme != null) anchorSec = Math.max(selProgramme.startSec, viewStart);
    }

    /** Channel up/down and coming back from the full-screen player: move the selection by whole rows. */
    void moveBy(int delta) {
        if (delta != 0) moveRow(delta);
    }

    private boolean moveRow(int delta) {
        int count = host == null ? 0 : host.rowCount();
        int next = selRow + delta;
        if (count == 0 || next < 0 || next >= count) return true; // at the end: nothing to do, and focus stays here
        topRow = next < topRow ? next : (next >= topRow + visibleRows() ? next - visibleRows() + 1 : topRow);
        selectAt(next, anchorSec, true);
        announceRows();
        invalidate();
        return true;
    }

    /** Previous/next programme of the channel; false at the left end so the focus can go to the category list. */
    private boolean moveAcross(int delta) {
        List<LiveTv.Programme> list = rowProgrammes(selRow);
        int first = LiveTv.firstInWindow(list, windowStart);
        if (list == null || first < 0 || selProgramme == null) {
            // No programme information: the view moves by half hours instead, so the time axis can still be explored.
            long before = viewStart;
            viewStart = LiveTv.clampView(viewStart + delta * STEP_SEC, spanSec(), windowStart, windowEnd);
            anchorSec = Math.max(anchorSec + (viewStart - before), windowStart);
            invalidate();
            return delta > 0 || viewStart != before;
        }
        int at = list.indexOf(selProgramme);
        if (at < 0) { // the lists were replaced under the selection: find the block again by time
            selectAt(selRow, anchorSec, true);
            invalidate();
            return true;
        }
        int next = at + delta;
        if (next < first || next >= list.size()) return delta > 0; // right end: stay; left end: let the focus leave
        selProgramme = list.get(next);
        viewStart = LiveTv.ensureVisible(viewStart, spanSec(), selProgramme.startSec, selProgramme.stopSec, windowStart, windowEnd);
        rememberAnchor();
        if (host != null) host.onSelected(selRow, selProgramme);
        invalidate();
        return true;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (host == null || host.rowCount() == 0) return super.onKeyDown(keyCode, event);
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return moveRow(1);
            case KeyEvent.KEYCODE_DPAD_UP:
                return moveRow(-1);
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return moveAcross(1);
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return moveAcross(-1);
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                return moveRow(visibleRows());
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                return moveRow(-visibleRows());
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // A short press opens the channel when the button is let go; holding it (0.7 s) marks the channel as a favorite instead.
                if (event.getRepeatCount() == 0) {
                    okDown = host.rowCount() > 0;
                    okHeld = false;
                } else if (okDown && !okHeld && event.getEventTime() - event.getDownTime() >= HOLD_MS) {
                    okHeld = true;
                    host.onFavorite(selRow);
                }
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            boolean open = okDown && !okHeld && host != null && host.rowCount() > 0;
            okDown = false;
            okHeld = false;
            if (open) host.onOpen(selRow);
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    // ---------------------------------------------------------------------- drawing
    private float xAt(long seconds) {
        return chanW + (seconds - viewStart) * pxPerSec;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(BG);
        if (host == null) return;
        int count = host.rowCount();
        int w = getWidth();
        int rows = visibleRows();
        long viewEnd = viewStart + spanSec();

        // Programme blocks and channel cells first, the time header and the "now" line over them.
        for (int i = 0; i <= rows && topRow + i < count; i++) {
            int row = topRow + i;
            int top = headerH + i * rowH;
            if (top >= getHeight()) break;
            drawRow(canvas, row, top, w, viewEnd);
        }
        drawHeader(canvas, w, viewEnd);
        if (nowSec >= viewStart && nowSec <= viewEnd) {
            float x = xAt(nowSec);
            line.setColor(0xFFFF5252);
            canvas.drawLine(x, headerH - dp(6), x, getHeight(), line);
        }
    }

    private void drawHeader(Canvas canvas, int w, long viewEnd) {
        fill.setColor(PANEL);
        canvas.drawRect(0, 0, w, headerH, fill);
        smallPaint.setColor(DIM);
        long t = ((viewStart + STEP_SEC - 1) / STEP_SEC) * STEP_SEC;
        for (; t <= viewEnd; t += STEP_SEC) {
            float x = xAt(t);
            if (x < chanW) continue;
            line.setColor(0xFF2A3A57);
            canvas.drawLine(x, headerH - dp(8), x, headerH, line);
            canvas.drawText(clock.at(t), x + dp(4), headerH - dp(10), smallPaint);
        }
        fill.setColor(PANEL);
        canvas.drawRect(0, 0, chanW, headerH, fill);
    }

    private void drawRow(Canvas canvas, int row, int top, int w, long viewEnd) {
        LiveTv.Channel c = host.channel(row);
        if (c == null) return;
        boolean selectedRow = row == selRow;
        boolean focused = hasFocus();
        int bottom = top + rowH - gap;

        // Programme blocks.
        canvas.save();
        canvas.clipRect(chanW, top, w, bottom + gap);
        List<LiveTv.Programme> list = host.programmes(c);
        boolean drewAny = false;
        if (list != null) {
            for (LiveTv.Programme p : list) {
                if (p.stopSec <= viewStart || p.startSec >= viewEnd) continue;
                drewAny = true;
                float left = Math.max(chanW, xAt(p.startSec));
                float right = Math.min(w, xAt(p.stopSec));
                if (right - left < dp(4)) continue;
                boolean airing = p.startSec <= nowSec && nowSec < p.stopSec;
                boolean selected = selectedRow && p == selProgramme;
                rect.set(left + gap, top, right - gap, bottom);
                fill.setColor(selected ? 0xFF2B4F7A : (airing ? BLOCK_NOW : BLOCK));
                canvas.drawRoundRect(rect, dp(6), dp(6), fill);
                if (selected) outline(canvas, rect, focused);
                drawProgrammeText(canvas, p, rect, airing);
            }
        }
        if (!drewAny) {
            // The web guide says the same in a row with nothing to show.
            rect.set(chanW + gap, top, w - gap, bottom);
            fill.setColor(BLOCK);
            canvas.drawRoundRect(rect, dp(6), dp(6), fill);
            if (selectedRow) outline(canvas, rect, focused);
            smallPaint.setColor(DIM);
            smallPaint.setTextSize(sp(14));
            canvas.drawText("No channel information", chanW + dp(14), top + rowH / 2f + dp(4), smallPaint);
            smallPaint.setTextSize(sp(12));
        }
        canvas.restore();

        // Channel cell (pinned on the left, over the blocks).
        rect.set(0, top, chanW - gap, bottom);
        fill.setColor(selectedRow ? PANEL_ROW : PANEL);
        canvas.drawRoundRect(rect, dp(6), dp(6), fill);
        if (selectedRow && focused) {
            // The block carries the selection outline; the cell is only tinted.
            fill.setColor(0x227CC4FF);
            canvas.drawRoundRect(rect, dp(6), dp(6), fill);
        }
        canvas.drawText(String.valueOf(c.number), dp(8), top + dp(18), numberPaint);
        if (host.isFavorite(c)) canvas.drawText("\u2605", chanW - dp(20), top + dp(18), starPaint);
        int textLeft = dp(8);
        Bitmap logo = host.logo(c);
        if (logo != null) {
            int size = dp(30);
            src.set(0, 0, logo.getWidth(), logo.getHeight());
            float scale = Math.min(size / (float) logo.getWidth(), size / (float) logo.getHeight());
            int lw = Math.max(1, (int) (logo.getWidth() * scale));
            int lh = Math.max(1, (int) (logo.getHeight() * scale));
            int lx = dp(8) + (size - lw) / 2;
            int ly = top + dp(22) + (size - lh) / 2 - dp(2);
            dst.set(lx, ly, lx + lw, ly + lh);
            canvas.drawBitmap(logo, src, dst, null);
        }
        textLeft = dp(8) + dp(30) + dp(8);
        StaticLayout layout = nameLayout(c, chanW - gap - textLeft - dp(6));
        canvas.save();
        canvas.translate(textLeft, top + Math.max(dp(2), (rowH - gap - layout.getHeight()) / 2f));
        layout.draw(canvas);
        canvas.restore();
    }

    private void outline(Canvas canvas, RectF r, boolean focused) {
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(dp(focused ? 3 : 2));
        line.setColor(focused ? ACCENT : 0x887CC4FF);
        canvas.drawRoundRect(r, dp(6), dp(6), line);
        line.setStyle(Paint.Style.FILL);
        line.setStrokeWidth(dp(2));
    }

    private void drawProgrammeText(Canvas canvas, LiveTv.Programme p, RectF block, boolean airing) {
        // Keep the title in view when the block starts off the left edge of the guide.
        float left = Math.max(block.left, chanW + gap) + dp(10);
        float room = block.right - left - dp(8);
        if (room < dp(20)) return;
        boolean past = p.stopSec <= nowSec;
        titlePaint.setColor(past ? PAST : TEXT);
        smallPaint.setColor(past ? PAST : DIM);
        CharSequence title = TextUtils.ellipsize(p.title, titlePaint, room, TextUtils.TruncateAt.END);
        canvas.drawText(title.toString(), left, block.top + dp(22), titlePaint);
        if (room >= dp(70)) {
            String time = clock.range(p.startSec, p.stopSec);
            CharSequence shown = TextUtils.ellipsize(time, smallPaint, room, TextUtils.TruncateAt.END);
            canvas.drawText(shown.toString(), left, block.top + dp(42), smallPaint);
        }
    }

    private StaticLayout nameLayout(LiveTv.Channel c, int width) {
        String key = c.id + "|" + width;
        StaticLayout layout = nameLayouts.get(key);
        if (layout == null) {
            layout = StaticLayout.Builder.obtain(c.name, 0, c.name.length(), namePaint, Math.max(dp(40), width))
                .setMaxLines(3)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .build();
            nameLayouts.put(key, layout);
        }
        return layout;
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        invalidate();
    }
}
