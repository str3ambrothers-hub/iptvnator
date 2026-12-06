import type { EpgGuideChannel } from './epg-guide-source';

/** A category's channel list is re-read when it is older than this, and again every this often while open. */
export const LIVE_REFRESH_MS = 10 * 60 * 1000;
/** Rows that must have answered before a category is judged to have no guide. */
const MIN_SETTLED = 5;

type RowState = 'idle' | 'loading' | 'loaded' | 'none' | 'error' | string;

/** TV and Windows app only. Kill switch: localStorage['live-refresh'] = 'off'. */
export function liveRefreshEnabled(): boolean {
    try {
        return (
            typeof document !== 'undefined' &&
            document.documentElement.classList.contains('tv-shell') &&
            localStorage.getItem('live-refresh') !== 'off'
        );
    } catch {
        return false;
    }
}

/**
 * A category counts as "no guide" (sports and the like, where a channel's name is the current game)
 * when at least half of the rows that have answered have no programmes or failed to load.
 */
export function isNoGuideCategory(
    channels: readonly EpgGuideChannel[],
    statusFor: (channelId: string) => RowState
): boolean {
    let settled = 0;
    let without = 0;
    for (const channel of channels) {
        const status = statusFor(channel.id);
        if (status === 'loaded') settled++;
        else if (status === 'none' || status === 'error') {
            settled++;
            without++;
        }
    }
    return (
        settled >= Math.min(MIN_SETTLED, channels.length) &&
        settled > 0 &&
        without * 2 >= settled
    );
}

/**
 * Keeps the channel names of the open "no guide" category current. Only that category is read
 * again, only when it is older than 10 minutes, and never more than one request at a time.
 */
export function createLiveRefresh(options: {
    refresh: (scopeId: string) => Promise<unknown>;
    now?: () => number;
}) {
    const now = options.now ?? Date.now;
    const last = new Map<string, number>();
    let busy = false;
    return {
        /** @returns whether a request was started. */
        maybeRefresh(
            scopeId: string,
            channels: readonly EpgGuideChannel[],
            statusFor: (channelId: string) => RowState
        ): boolean {
            if (busy || !scopeId || scopeId === 'all') return false;
            if (typeof document !== 'undefined' && document.hidden) return false;
            const at = last.get(scopeId);
            if (at !== undefined && now() - at < LIVE_REFRESH_MS) return false;
            if (!isNoGuideCategory(channels, statusFor)) return false;
            last.set(scopeId, now());
            busy = true;
            void Promise.resolve(options.refresh(scopeId))
                .catch(() => undefined)
                .finally(() => (busy = false));
            return true;
        },
    };
}
