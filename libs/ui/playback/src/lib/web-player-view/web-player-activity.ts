import type { PlaybackActivityEvents } from '@iptvnator/services/activity-events';
import {
    createRandomId,
    type PlaybackPositionData,
    type PlayerContentInfo,
    ResolvedPortalPlayback,
} from '@iptvnator/shared/interfaces';
import {
    markNativePosition,
    releaseNativePosition,
} from '@iptvnator/portal/shared/util';
import type { PlayerTimeUpdate } from '../playback-history/player-time-update';

interface NativeTarget {
    readonly tail: string;
    readonly info: PlayerContentInfo;
    readonly activity: PlaybackActivityEvents | null;
    /** The app's own local save (where "Continue" reads from); the sync `activity` below is off unless a server is linked. */
    readonly save: LocalSave | null;
    /** Its own unsaved snapshot is out of date once the shell's player has played. */
    readonly drop: () => void;
}

/** Writes a position to the app's own store (the same one the page's player saves to). */
export type LocalSave = (
    playlistId: string,
    position: PlaybackPositionData
) => Promise<void>;

/** The last movie or episode opened; the TV shell's own player reports back to it (see below). */
let nativeTarget: NativeTarget | undefined;
let nativeListening = false;

function urlTail(url: string): string {
    return url.split('?')[0].split('/').pop() ?? '';
}

/** Past this share of the length a movie or episode counts as watched to the end. */
const FINISHED_SHARE = 0.95;

function adoptQueued(tail: string | undefined): NativeTarget | undefined {
    const current = nativeTarget;
    const queued = (
        window as unknown as {
            __tvEpisodeInfos?: Record<
                string,
                { url: string; title: string; info: PlayerContentInfo }
            >;
        }
    ).__tvEpisodeInfos?.[tail ?? ''];
    if (!current || !queued) return undefined;
    new WebPlayerActivity(current.activity, current.save).begin({
        streamUrl: queued.url,
        title: queued.title,
        contentInfo: { ...queued.info, activitySessionId: createRandomId() },
    });
    return nativeTarget?.tail === tail ? nativeTarget : undefined;
}

/**
 * The Android TV shell plays movies and episodes in its own player, so the page's player never sees
 * them advance. The shell asks where to start through `window.__tvResumeAt`, and reports where the viewer
 * stopped with `tvshell:native-position`; this saves that the way the page's own player does, which
 * is what makes the "Continue" button appear. This outlives the page's player (the shell closes it).
 */
function listenForNativePosition(): void {
    if (nativeListening || typeof document === 'undefined') return;
    nativeListening = true;
    document.addEventListener('tvshell:native-position', (event) => {
        const d = (
            event as CustomEvent<{
                tail?: string;
                positionSeconds?: number;
                durationSeconds?: number;
            }>
        ).detail;
        const dbg = ((window as unknown as { __tvPosDebug?: Record<string, unknown> })
            .__tvPosDebug ??= { heard: 0, saved: 0 });
        dbg['heard'] = Number(dbg['heard']) + 1;
        dbg['tail'] = d?.tail;
        dbg['pos'] = d?.positionSeconds;
        dbg['target'] = nativeTarget?.tail ?? 'none';
        let target = nativeTarget;
        // The shell played on to a queued episode: the page's own player never opened it.
        if (target && d && d.tail !== target.tail) target = adoptQueued(d.tail);
        if (!target || !d || d.tail !== target.tail) return;
        const duration = Number(d.durationSeconds) || 0;
        let position = Number(d.positionSeconds) || 0;
        if (!(position > 0)) return;
        target.drop();
        // The page's own player must not save its older start position over this one.
        markNativePosition(target.info);
        if (duration > 0 && position >= duration * FINISHED_SHARE)
            position = duration;
        const saved: PlaybackPositionData = {
            ...target.info,
            positionSeconds: position,
            durationSeconds: duration,
        };
        // The app's own store first: that is what the "Continue" button and the dashboard read. (The sync layer
        // below is only active when a server is linked, so it cannot be the only writer.)
        if (target.save) {
            void target
                .save(target.info.playlistId, saved)
                .then(() => {
                    dbg['saved'] = Number(dbg['saved']) + 1;
                    dbg['savedAt'] = Date.now();
                    return window.dispatchEvent(
                        new CustomEvent('tvshell:position-saved', {
                            detail: saved,
                        })
                    );
                })
                .catch((e) => {
                    dbg['err'] = String(e);
                });
        }
        if (target.activity?.active()) {
            void target.activity.checkpoint(saved).catch(() => undefined);
        }
    });
}

/** Saves only owned non-live media; a new session never inherits the old snapshot. */
export class WebPlayerActivity {
    private latest?: PlaybackPositionData;
    private last?: PlaybackPositionData;
    private savedAt = 0;
    private session?: string;
    private resumeSettled = false;
    constructor(
        private readonly activity: PlaybackActivityEvents | null,
        private readonly save: LocalSave | null = null
    ) {}
    begin(playback: ResolvedPortalPlayback | null): void {
        this.announceToShell(playback);
        if (!playback?.contentInfo || playback.isLive) {
            this.flush();
            this.latest = undefined;
            this.session = undefined;
            this.resumeSettled = false;
            return;
        }
        if (this.session !== playback.contentInfo.activitySessionId) {
            this.flush();
            this.latest = undefined;
            this.resumeSettled = false;
        }
        void this.activity
            ?.begin(playback.contentInfo, playback.startTime, playback.title)
            .catch(() => undefined);
        this.session = playback.contentInfo.activitySessionId;
    }
    private announceToShell(playback: ResolvedPortalPlayback | null): void {
        if (typeof window === 'undefined') return;
        const w = window as unknown as { __tvResumeAt?: unknown };
        if (!playback?.contentInfo || playback.isLive || !playback.streamUrl) {
            delete w.__tvResumeAt;
            return;
        }
        const tail = urlTail(playback.streamUrl);
        releaseNativePosition(playback.contentInfo);
        nativeTarget = {
            tail,
            info: playback.contentInfo,
            activity: this.activity,
            save: this.save,
            drop: () => {
                this.last = undefined;
                this.latest = undefined;
            },
        };
        w.__tvResumeAt = { tail, seconds: playback.startTime ?? 0 };
        listenForNativePosition();
    }
    record(
        playback: ResolvedPortalPlayback | null,
        event: PlayerTimeUpdate
    ): boolean {
        const info = playback?.contentInfo;
        if (!info?.activitySessionId || !this.activity?.active()) return true;
        if (!this.resumeSettled) {
            const start = playback?.startTime ?? 0;
            const reachable = !(event.duration > 0) || start < event.duration;
            if (reachable && start > 0 && event.currentTime < start - 5)
                return false;
            this.resumeSettled = true;
        }
        this.last = {
            ...info,
            positionSeconds: event.currentTime,
            durationSeconds: event.duration,
        };
        this.latest = this.last;
        if (Date.now() - this.savedAt >= 5000 || event.playing === false)
            this.flush();
        return true;
    }
    finish(): void {
        const duration = this.latest?.durationSeconds;
        if (this.latest && duration && Number.isFinite(duration))
            this.last = { ...this.latest, positionSeconds: duration };
        this.flush();
    }
    flush(): void {
        if (!this.last) return;
        const position = this.last;
        this.last = undefined;
        this.savedAt = Date.now();
        void this.activity?.checkpoint(position).catch(() => undefined);
    }
}
