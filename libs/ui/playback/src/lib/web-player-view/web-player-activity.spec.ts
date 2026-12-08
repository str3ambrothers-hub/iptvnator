import { WebPlayerActivity } from './web-player-activity';
import { nativeOwnsPosition } from '@iptvnator/portal/shared/util';
import type { PlaybackActivityEvents } from '@iptvnator/services/activity-events';
import type { ResolvedPortalPlayback } from '@iptvnator/shared/interfaces';

const playback = (session: string): ResolvedPortalPlayback => ({
    streamUrl: 'https://media.test/movie',
    title: 'Movie',
    contentInfo: {
        playlistId: 'source',
        contentType: 'vod',
        contentXtreamId: 1,
        activitySessionId: session,
    },
});
function harness(enabled = true) {
    const events: PlaybackActivityEvents = {
        active: () => enabled,
        begin: jest.fn(async () => undefined),
        checkpoint: jest.fn(async () => undefined),
        register: jest.fn(async () => undefined),
    };
    return { events, activity: new WebPlayerActivity(events) };
}
describe('owned web-player activity', () => {
    afterEach(() => jest.restoreAllMocks());
    it('keeps the shared resume point while the initial seek settles, then saves deliberate rewinds', () => {
        const { events, activity } = harness();
        const media = { ...playback('resumed'), startTime: 60 };
        activity.begin(media);
        activity.record(media, {
            currentTime: 0,
            duration: 100,
            playing: false,
        });
        activity.flush();
        expect(events.checkpoint).not.toHaveBeenCalled();
        activity.record(media, {
            currentTime: 58,
            duration: 100,
            playing: false,
        });
        activity.record(media, {
            currentTime: 10,
            duration: 100,
            playing: false,
        });
        expect(events.checkpoint).toHaveBeenLastCalledWith(
            expect.objectContaining({ positionSeconds: 10 })
        );
    });
    it('accepts progress when a shorter stream cannot reach the requested resume point', () => {
        const { events, activity } = harness();
        const media = { ...playback('shorter'), startTime: 60 };
        activity.begin(media);
        activity.record(media, { currentTime: 2, duration: 6, playing: false });
        expect(events.checkpoint).toHaveBeenCalledWith(
            expect.objectContaining({ positionSeconds: 2 })
        );
    });
    it('flushes the last short-video position even between periodic checkpoints', () => {
        jest.spyOn(Date, 'now').mockReturnValue(10000);
        const { events, activity } = harness();
        const media = playback('a');
        activity.begin(media);
        activity.record(media, { currentTime: 2, duration: 6, playing: true });
        activity.record(media, {
            currentTime: 5.8,
            duration: 6,
            playing: true,
        });
        expect(events.checkpoint).toHaveBeenCalledTimes(1);
        activity.flush();
        expect(events.checkpoint).toHaveBeenLastCalledWith(
            expect.objectContaining({
                activitySessionId: 'a',
                positionSeconds: 5.8,
                durationSeconds: 6,
            })
        );
        activity.flush();
        expect(events.checkpoint).toHaveBeenCalledTimes(2);
    });
    it('keeps an old pending snapshot attached to its original session when switching content', () => {
        jest.spyOn(Date, 'now').mockReturnValue(10000);
        const { events, activity } = harness();
        const first = playback('a');
        const next = playback('b');
        activity.begin(first);
        activity.record(first, { currentTime: 10, duration: 100 });
        activity.record(first, { currentTime: 12, duration: 100 });
        activity.begin(next);
        expect(events.checkpoint).toHaveBeenLastCalledWith(
            expect.objectContaining({
                activitySessionId: 'a',
                positionSeconds: 12,
            })
        );
        activity.record(next, {
            currentTime: 1,
            duration: 100,
            playing: false,
        });
        expect(events.checkpoint).toHaveBeenLastCalledWith(
            expect.objectContaining({
                activitySessionId: 'b',
                positionSeconds: 1,
            })
        );
    });
    it('does not persist playback through activity when consent is disabled', () => {
        const { events, activity } = harness(false);
        activity.record(playback('old-local-session'), {
            currentTime: 99,
            duration: 100,
            playing: false,
        });
        activity.flush();
        expect(events.checkpoint).not.toHaveBeenCalled();
    });
    it('records actual completion even when the final fractional tick was already flushed', () => {
        const { events, activity } = harness();
        const media = playback('short');
        activity.begin(media);
        activity.record(media, {
            currentTime: 5.98,
            duration: 6,
            playing: false,
        });
        activity.finish();
        expect(events.checkpoint).toHaveBeenLastCalledWith(
            expect.objectContaining({
                activitySessionId: 'short',
                positionSeconds: 6,
                durationSeconds: 6,
            })
        );
    });
    it('does not complete the old movie when the same view switches to a live stream', () => {
        const { events, activity } = harness();
        const media = playback('movie');
        activity.begin(media);
        activity.record(media, {
            currentTime: 35,
            duration: 100,
            playing: true,
        });
        activity.begin({
            streamUrl: 'https://live.test/stream',
            title: 'Live',
            isLive: true,
        });
        const calls = (events.checkpoint as jest.Mock).mock.calls.length;
        activity.finish();
        expect(events.checkpoint).toHaveBeenCalledTimes(calls);
    });
    describe('the TV shell player', () => {
        const report = (position: number, duration: number) =>
            document.dispatchEvent(
                new CustomEvent('tvshell:native-position', {
                    detail: {
                        tail: 'movie',
                        positionSeconds: position,
                        durationSeconds: duration,
                    },
                })
            );
        afterEach(() => delete (window as any).__tvResumeAt);
        it('names the start point to the shell and saves where the shell player stopped', () => {
            const { events, activity } = harness();
            activity.begin({ ...playback('native'), startTime: 90 });
            expect((window as any).__tvResumeAt).toEqual({
                tail: 'movie',
                seconds: 90,
            });
            report(1200, 6000);
            expect(events.checkpoint).toHaveBeenLastCalledWith(
                expect.objectContaining({
                    contentXtreamId: 1,
                    positionSeconds: 1200,
                    durationSeconds: 6000,
                })
            );
        });
        it('counts the last 5% as watched and ignores another stream', () => {
            const { events, activity } = harness();
            activity.begin(playback('native2'));
            report(5800, 6000);
            expect(events.checkpoint).toHaveBeenLastCalledWith(
                expect.objectContaining({ positionSeconds: 6000 })
            );
            document.dispatchEvent(
                new CustomEvent('tvshell:native-position', {
                    detail: { tail: 'other', positionSeconds: 10, durationSeconds: 60 },
                })
            );
            expect(events.checkpoint).toHaveBeenCalledTimes(1);
        });
        it('saves to the app\'s own store even when no sync is active, and tells the page', async () => {
            const save = jest.fn(async () => undefined);
            const events: PlaybackActivityEvents = {
                active: () => false,
                begin: jest.fn(async () => undefined),
                checkpoint: jest.fn(async () => undefined),
                register: jest.fn(async () => undefined),
            };
            const heard = jest.fn();
            window.addEventListener('tvshell:position-saved', heard);
            new WebPlayerActivity(events, save).begin(playback('local'));
            report(300, 6000);
            await Promise.resolve();
            await Promise.resolve();
            window.removeEventListener('tvshell:position-saved', heard);
            expect(save).toHaveBeenCalledWith(
                'source',
                expect.objectContaining({
                    contentXtreamId: 1,
                    positionSeconds: 300,
                    durationSeconds: 6000,
                })
            );
            expect(events.checkpoint).not.toHaveBeenCalled();
            expect(heard).toHaveBeenCalledTimes(1);
        });
        it('stops the page\'s own player saving over the shell\'s position until a new playback starts', () => {
            const { activity } = harness();
            const media = playback('native4');
            activity.begin(media);
            expect(nativeOwnsPosition(media.contentInfo!)).toBe(false);
            report(700, 6000);
            expect(nativeOwnsPosition(media.contentInfo!)).toBe(true);
            activity.begin(media);
            expect(nativeOwnsPosition(media.contentInfo!)).toBe(false);
        });
        it('drops the page player\'s stale snapshot', () => {
            const { events, activity } = harness();
            const media = playback('native3');
            activity.begin(media);
            activity.record(media, { currentTime: 1, duration: 6000, playing: false });
            (events.checkpoint as jest.Mock).mockClear();
            activity.record(media, { currentTime: 2, duration: 6000, playing: true });
            report(900, 6000);
            (events.checkpoint as jest.Mock).mockClear();
            activity.flush();
            expect(events.checkpoint).not.toHaveBeenCalled();
        });
    });
});
