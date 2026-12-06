import { EpgProgram } from '@iptvnator/shared/interfaces';
import { keptScheduleCache, XtreamGuideScheduleCache } from './xtream-guide-schedule-cache';

function deferredSchedules() {
    const finish: Array<(programs: EpgProgram[]) => void> = [];
    const pending = jest.fn<
        Promise<EpgProgram[]>,
        [{ signal: AbortSignal; sessionId?: string }]
    >(() => new Promise((resolve) => finish.push(resolve)));
    return { pending, finish };
}

describe('XtreamGuideScheduleCache', () => {
    afterEach(() => jest.useRealTimers());

    it('reuses an empty schedule briefly and requests it again after expiry', async () => {
        const cache = new XtreamGuideScheduleCache(jest.fn());
        const clock = jest.spyOn(Date, 'now').mockReturnValue(0);
        const fetch = jest.fn(async () => []);
        try {
            await cache.load('1', () => undefined, fetch);
            clock.mockReturnValue(60_000);
            await cache.load('1', () => undefined, fetch);
            expect(fetch).toHaveBeenCalledTimes(1);
            clock.mockReturnValue(300_000);
            await cache.load('1', () => undefined, fetch);
            expect(fetch).toHaveBeenCalledTimes(2);
        } finally {
            clock.mockRestore();
        }
    });
    it('coalesces duplicate requests and limits provider work to two slots', async () => {
        const cache = new XtreamGuideScheduleCache(jest.fn());
        const finish: Array<(programs: EpgProgram[]) => void> = [];
        let onThirdStart!: () => void;
        const thirdStarted = new Promise<void>(
            (resolve) => (onThirdStart = resolve)
        );
        const fetch = jest.fn(
            () =>
                new Promise<EpgProgram[]>((resolve) => {
                    finish.push(resolve);
                    if (finish.length === 3) onThirdStart();
                })
        );
        const current = () => undefined;
        const first = cache.load('1', current, fetch);
        const duplicate = cache.load('1', current, fetch);
        const second = cache.load('2', current, fetch);
        const third = cache.load('3', current, fetch);
        expect(fetch).toHaveBeenCalledTimes(2);
        finish[0]([]);
        expect(await first).toEqual([]);
        expect(await duplicate).toEqual([]);
        expect(fetch).toHaveBeenCalledTimes(2);
        await thirdStarted;
        expect(fetch).toHaveBeenCalledTimes(3);
        finish[1]([]);
        finish[2]([]);
        await Promise.all([second, third]);
    });

    it('lets the rows on screen go ahead of the background scan', async () => {
        const cache = new XtreamGuideScheduleCache(jest.fn());
        const { pending, finish } = deferredSchedules();
        const current = () => undefined;
        const scan1 = cache.load('1', current, pending, undefined, true);
        const scan2 = cache.load('2', current, pending, undefined, true);
        const row = cache.load('3', current, pending);
        // One slot is always kept free: the second scan request waits, the visible row starts.
        expect(pending).toHaveBeenCalledTimes(2);
        finish[0]([]);
        finish[1]([]);
        await Promise.all([scan1, row]);
        // Once a slot is free the waiting scan request goes ahead.
        await new Promise((resolve) => setTimeout(resolve, 400));
        expect(pending).toHaveBeenCalledTimes(3);
        finish[2]([]);
        await scan2;
    });

    it('cancels all consumers on clear but keeps slots for their unsettled transports', async () => {
        jest.useFakeTimers();
        const cancelTransport = jest.fn();
        const cache = new XtreamGuideScheduleCache(cancelTransport);
        const { pending, finish } = deferredSchedules();
        const current = () => undefined;
        const first = cache.load('1', current, pending);
        const second = cache.load('2', current, pending);
        const queued = cache.load('3', current, pending);
        const oldResults = Promise.allSettled([first, second, queued]);
        expect(pending).toHaveBeenCalledTimes(2);
        const oldRequest = pending.mock.calls[0][0];

        cache.clear();
        expect(oldRequest.signal.aborted).toBe(true);
        expect(cancelTransport).toHaveBeenCalledWith(oldRequest.sessionId);
        expect(await oldResults).toEqual(
            Array.from({ length: 3 }, () =>
                expect.objectContaining({
                    status: 'rejected',
                    reason: expect.objectContaining({ name: 'AbortError' }),
                })
            )
        );
        expect(pending).toHaveBeenCalledTimes(2);
        const fresh = jest.fn(async () => []);
        const newSession = cache.load('1', current, fresh);
        await jest.advanceTimersByTimeAsync(250);
        expect(fresh).not.toHaveBeenCalled();
        finish[0]([]);
        await jest.advanceTimersByTimeAsync(250);
        await expect(newSession).resolves.toEqual([]);
        expect(fresh).toHaveBeenCalledTimes(1);
        finish[1]([]);
    });

    it('aborts transport after the last consumer leaves and frees the slot on settlement', async () => {
        jest.useFakeTimers();
        const cancelTransport = jest.fn();
        const cache = new XtreamGuideScheduleCache(cancelTransport);
        const { pending, finish } = deferredSchedules();
        const viewport = new AbortController();
        const search = new AbortController();
        const current = () => undefined;
        const viewportResult = expect(
            cache.load('1', current, pending, viewport.signal)
        ).rejects.toMatchObject({ name: 'AbortError' });
        const searchResult = expect(
            cache.load('1', current, pending, search.signal)
        ).rejects.toMatchObject({ name: 'AbortError' });
        const otherResult = expect(
            cache.load('2', current, pending)
        ).rejects.toMatchObject({ name: 'AbortError' });
        const fresh = jest.fn(async () => []);
        const queued = cache.load('3', current, fresh);
        const shared = pending.mock.calls[0][0];
        expect(pending).toHaveBeenCalledTimes(2);

        viewport.abort();
        await viewportResult;
        expect(shared.signal.aborted).toBe(false);
        expect(fresh).not.toHaveBeenCalled();

        search.abort();
        await searchResult;
        expect(shared.signal.aborted).toBe(true);
        expect(cancelTransport).toHaveBeenCalledWith(shared.sessionId);
        await jest.advanceTimersByTimeAsync(250);
        expect(fresh).not.toHaveBeenCalled();
        finish[0]([]);
        await jest.advanceTimersByTimeAsync(250);
        await expect(queued).resolves.toEqual([]);
        cache.clear();
        await otherResult;
        finish[1]([]);
    });

    it('TV app: keeps a schedule with programmes for 8 hours, an empty one for 5 minutes', async () => {
        document.documentElement.classList.add('tv-shell');
        const clock = jest.spyOn(Date, 'now').mockReturnValue(0);
        try {
            const cache = new XtreamGuideScheduleCache<unknown[]>(jest.fn());
            const full = jest.fn(async () => [{}]);
            const empty = jest.fn(async () => []);
            await cache.load('full', () => undefined, full);
            await cache.load('empty', () => undefined, empty);
            clock.mockReturnValue(10 * 60_000);
            await cache.load('full', () => undefined, full);
            await cache.load('empty', () => undefined, empty);
            expect(full).toHaveBeenCalledTimes(1);
            expect(empty).toHaveBeenCalledTimes(2);
            clock.mockReturnValue(7 * 3_600_000);
            await cache.load('full', () => undefined, full);
            expect(full).toHaveBeenCalledTimes(1);
            clock.mockReturnValue(8 * 3_600_000 + 60_000);
            await cache.load('full', () => undefined, full);
            expect(full).toHaveBeenCalledTimes(2);
        } finally {
            clock.mockRestore();
            document.documentElement.classList.remove('tv-shell');
        }
    });

    describe('a screen built again for the same playlist (TV app)', () => {
        beforeEach(() => document.documentElement.classList.add('tv-shell'));
        afterEach(() => document.documentElement.classList.remove('tv-shell'));

        it('gets the cache the first screen filled', () => {
            const first = new XtreamGuideScheduleCache<string>(() => undefined);
            expect(keptScheduleCache('p1', 't', first)).toBe(first);
            first.put('channel-a', 'programmes');

            const second = new XtreamGuideScheduleCache<string>(() => undefined);
            const used = keptScheduleCache('p1', 't', second);

            expect(used).toBe(first);
            expect(used.peek('channel-a')).toBe('programmes');
        });

        it('starts empty for another playlist or other guide sources', () => {
            // The kept caches live in the module, so this test starts from its own playlist name.
            const first = new XtreamGuideScheduleCache<string>(() => undefined);
            expect(keptScheduleCache('own-p1', 't', first)).toBe(first);
            first.put('channel-a', 'programmes');

            const other = new XtreamGuideScheduleCache<string>(() => undefined);
            expect(keptScheduleCache('own-p2', 't', other)).toBe(other);
            expect(first.peek('channel-a')).toBeUndefined();

            const changed = new XtreamGuideScheduleCache<string>(() => undefined);
            expect(keptScheduleCache('own-p2', 'other-sources', changed)).toBe(changed);
        });

        it('is off with the kill switch', () => {
            localStorage.setItem('guide-keep-scans', 'off');
            try {
                const first = new XtreamGuideScheduleCache<string>(() => undefined);
                keptScheduleCache('p3', 't', first);
                const second = new XtreamGuideScheduleCache<string>(() => undefined);
                expect(keptScheduleCache('p3', 't', second)).toBe(second);
            } finally {
                localStorage.removeItem('guide-keep-scans');
            }
        });
    });
});
