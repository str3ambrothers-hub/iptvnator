import type { EpgGuideChannel } from './epg-guide-source';
import {
    LIVE_REFRESH_MS,
    createLiveRefresh,
    isNoGuideCategory,
} from './epg-guide-live-refresh';

const rows = (n: number) =>
    Array.from({ length: n }, (_, i) => ({ id: String(i) }) as EpgGuideChannel);

describe('isNoGuideCategory', () => {
    it('is true when most answered rows have no guide or failed', () => {
        const status = (id: string) => (Number(id) < 4 ? 'none' : 'error');
        expect(isNoGuideCategory(rows(8), status)).toBe(true);
    });
    it('is false for a normal category', () => {
        expect(isNoGuideCategory(rows(8), () => 'loaded')).toBe(false);
    });
    it('waits until enough rows have answered', () => {
        expect(isNoGuideCategory(rows(8), () => 'idle')).toBe(false);
        const status = (id: string) => (id === '0' ? 'none' : 'idle');
        expect(isNoGuideCategory(rows(8), status)).toBe(false);
    });
});

describe('createLiveRefresh', () => {
    let t = 1_000_000;
    let refresh: jest.Mock;
    let controller: ReturnType<typeof createLiveRefresh>;
    const none = () => 'none';
    beforeEach(() => {
        t = 1_000_000;
        refresh = jest.fn().mockResolvedValue(true);
        controller = createLiveRefresh({ refresh, now: () => t });
    });

    it('refreshes a no-guide category once, then not until 10 minutes pass', async () => {
        expect(controller.maybeRefresh('12', rows(8), none)).toBe(true);
        await Promise.resolve();
        await Promise.resolve();
        t += LIVE_REFRESH_MS - 1000;
        expect(controller.maybeRefresh('12', rows(8), none)).toBe(false);
        t += 2000;
        expect(controller.maybeRefresh('12', rows(8), none)).toBe(true);
        expect(refresh).toHaveBeenCalledTimes(2);
        expect(refresh).toHaveBeenCalledWith('12');
    });
    it('leaves categories with a guide and the all-channels view alone', () => {
        expect(controller.maybeRefresh('12', rows(8), () => 'loaded')).toBe(false);
        expect(controller.maybeRefresh('all', rows(8), none)).toBe(false);
        expect(refresh).not.toHaveBeenCalled();
    });
    it('does not start a second request while one is running', () => {
        refresh.mockReturnValue(new Promise(() => undefined));
        expect(controller.maybeRefresh('1', rows(8), none)).toBe(true);
        expect(controller.maybeRefresh('2', rows(8), none)).toBe(false);
    });
});
