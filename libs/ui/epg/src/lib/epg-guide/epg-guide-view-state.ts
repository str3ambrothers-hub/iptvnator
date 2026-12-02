import { computed, effect, signal, type WritableSignal } from '@angular/core';
import { foldSearchText, EpgProgram } from '@iptvnator/shared/interfaces';
import {
    EpgDateNavigationDirection,
    getTodayEpgDateKey,
    shiftEpgDateKey,
} from '../epg-date';
import { TimelineRenderBlock } from '../epg-timeline/epg-timeline-render.util';
import {
    buildGuideDayAxis,
    EpgGuideDayAxis,
    buildGuideRowBlocks,
    buildGuideTicks,
    EPG_GUIDE_ROW_HEIGHT_PX,
    EpgGuideDensity,
    guideNowLeftPx,
    guideTrackWidthPx,
} from './epg-guide-layout.util';
import {
    clampGuideZoom,
    epgGuideOnlyWithEpgDefault,
    persistEpgGuidePreferences,
    restoreEpgGuidePreferences,
} from './epg-guide-preferences';
import { EpgGuideChannel } from './epg-guide-source';

const HOUR_MS = 3_600_000;
/** The TV app only holds programmes from an hour ago to 12 hours ahead (see xtream-guide-schedules). */
const TV_AHEAD_HOURS = 12;

/**
 * TV app and Windows app, today: the guide starts at the hour the viewer is in and stops 12 hours
 * ahead, instead of starting at midnight with hours nobody pulled programmes for. Programmes that
 * began earlier are clipped at the left edge. Kill switch: localStorage['guide-axis'] = 'off'.
 */
export function tvTodayAxis(day: EpgGuideDayAxis, nowMs: number): EpgGuideDayAxis {
    try {
        if (
            !globalThis.document?.documentElement.classList.contains('tv-shell') ||
            globalThis.localStorage?.getItem('guide-axis') === 'off' ||
            nowMs < day.startMs ||
            nowMs >= day.endMs
        ) {
            return day;
        }
        // Whole hours of the viewer's clock (zones with a half-hour offset aside, which the ticks follow).
        const start = new Date(nowMs);
        start.setMinutes(0, 0, 0);
        const startMs = Math.max(day.startMs, start.getTime());
        const endMs = Math.min(day.endMs, startMs + TV_AHEAD_HOURS * HOUR_MS);
        // Under three hours left in the day would be a sliver: keep the full day's end.
        return endMs - startMs < 3 * HOUR_MS ? { ...day, startMs } : { ...day, startMs, endMs };
    } catch {
        return day;
    }
}

/** How often the guide re-reads the clock; drives "on now" and the now-line. */
const CLOCK_TICK_MS = 60_000;

/**
 * Everything the guide renders itself from: the selected day, the persisted
 * view preferences (zoom, density, "only with EPG"), the channel filter, the
 * clock and the derived day geometry. It owns its own minute timer and the
 * preference-persisting effect, so it must be constructed inside an injection
 * context and released with `destroy()`.
 *
 * Split out of the shell component, which keeps ownership of the data source,
 * keyboard focus and the viewport.
 */
export class EpgGuideViewState {
    private readonly preferences = restoreEpgGuidePreferences();

    readonly dayKey = signal(getTodayEpgDateKey());
    readonly zoom = signal(this.preferences.zoom);
    readonly density = signal<EpgGuideDensity>(this.preferences.density);
    readonly onlyWithEpg: WritableSignal<boolean>;
    readonly filter = signal('');
    readonly nowMs = signal(Date.now());
    /** The viewport's horizontal offset; the ruler and now-line follow it. */
    readonly scrollLeft = signal(0);

    readonly axis = computed(
        () => {
            const day = buildGuideDayAxis(this.dayKey());
            return tvTodayAxis(day, this.nowMs());
        },
        // The clock ticks every minute; the axis only moves on the hour.
        {
            equal: (a, b) =>
                a.dayKey === b.dayKey &&
                a.startMs === b.startMs &&
                a.endMs === b.endMs,
        }
    );
    readonly isToday = computed(() => {
        this.nowMs();
        return this.dayKey() === getTodayEpgDateKey();
    });
    readonly ticks = computed(() => buildGuideTicks(this.axis(), this.zoom()));
    readonly trackWidthPx = computed(() =>
        guideTrackWidthPx(this.axis(), this.zoom())
    );
    readonly nowLeftPx = computed(() =>
        guideNowLeftPx(this.axis(), this.nowMs(), this.zoom())
    );
    /**
     * The now-line's x inside the scrolling lane, or `null` when it is not on
     * the selected day or has scrolled behind the sticky channel column — the
     * clip layer starts at the column's right edge, so a negative offset would
     * otherwise be painted under it.
     */
    readonly nowLineLeftPx = computed(() => {
        const nowX = this.nowLeftPx();
        if (nowX === null) {
            return null;
        }
        const left = nowX - this.scrollLeft();
        return left >= 0 ? left : null;
    });
    readonly rowHeightPx = computed(
        () => EPG_GUIDE_ROW_HEIGHT_PX[this.density()]
    );

    private readonly clock = window.setInterval(
        () => this.nowMs.set(Date.now()),
        CLOCK_TICK_MS
    );

    constructor(rememberCoverageFilter = true) {
        // Providers that check coverage per channel (Xtream) do not remember the toggle, so the TV
        // app's "on" default has to apply every time the guide opens.
        this.onlyWithEpg = signal(
            rememberCoverageFilter
                ? this.preferences.onlyWithEpg
                : epgGuideOnlyWithEpgDefault()
        );
        effect(() =>
            persistEpgGuidePreferences({
                density: this.density(),
                zoom: this.zoom(),
                onlyWithEpg: rememberCoverageFilter
                    ? this.onlyWithEpg()
                    : this.preferences.onlyWithEpg,
            })
        );
    }

    /**
     * Apply the channel filter and the "only with EPG" toggle. `isCovered` is
     * called synchronously, so a signal it reads is tracked by the caller's
     * own computed.
     */
    filterRows(
        channels: readonly EpgGuideChannel[],
        isCovered: (channelId: string) => boolean,
        numberByDisplayedOrder = false,
        coverageSettled = false
    ): EpgGuideChannel[] {
        const needle = foldSearchText(this.filter().trim());
        const onlyWithEpg = this.onlyWithEpg();
        const named = channels.filter(
            (channel) => !needle || foldSearchText(channel.name).includes(needle)
        );
        let visible = onlyWithEpg
            ? named.filter((channel) => isCovered(channel.id))
            : named;
        // A category that is mostly without a guide (sports, say) would be left nearly empty by the
        // toggle, so once the check has finished, such a category is shown whole. Rows without a
        // guide say so. Kill switch: localStorage['guide-keep-sparse'] = 'off'.
        if (
            onlyWithEpg &&
            coverageSettled &&
            named.length > 0 &&
            visible.length * 2 < named.length &&
            sparseCategoriesShown()
        ) {
            visible = named;
        }
        return numberByDisplayedOrder
            ? visible.map((row, index) =>
                  row.number === index + 1 ? row : { ...row, number: index + 1 }
              )
            : visible;
    }

    setZoom(value: number): void {
        this.zoom.set(clampGuideZoom(value));
    }

    stepDay(direction: EpgDateNavigationDirection): void {
        this.dayKey.set(shiftEpgDateKey(this.dayKey(), direction));
    }

    /** Select today and re-read the clock; the caller does the scrolling. */
    goToToday(): void {
        this.dayKey.set(getTodayEpgDateKey());
        this.nowMs.set(Date.now());
    }

    /**
     * Row-block geometry for the current day, zoom and clock — the same layout
     * the row component renders, needed by keyboard focus and scroll reveal.
     */
    blocksFor(
        programs: readonly EpgProgram[],
        offsetMinutes: number,
        canWatch?: (program: EpgProgram) => boolean
    ): TimelineRenderBlock[] {
        return buildGuideRowBlocks(programs, {
            axis: this.axis(),
            hourWidthPx: this.zoom(),
            nowMs: this.nowMs(),
            offsetMinutes,
            canWatch,
        });
    }

    destroy(): void {
        window.clearInterval(this.clock);
    }
}

function sparseCategoriesShown(): boolean {
    try {
        return (
            typeof document !== 'undefined' &&
            document.documentElement.classList.contains('tv-shell') &&
            localStorage.getItem('guide-keep-sparse') !== 'off'
        );
    } catch {
        return false;
    }
}
