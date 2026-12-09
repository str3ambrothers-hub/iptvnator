import type { PlayerContentInfo } from '@iptvnator/shared/interfaces';

/**
 * Windows and Fire TV apps only: tells the app's VLC launcher which episodes follow the one that was just picked, so
 * VLC can play the rest of the season one after another. The launcher reads `window.__tvEpisodeQueue`
 * when the page's stream is handed to VLC. Kill switch: localStorage['vlc-next-episode'] = 'off'.
 */
export interface DesktopEpisodeQueue {
    /** The picked episode's link. */
    url: string;
    /** The links of the episodes after it in the same season, in order. */
    next: string[];
}

const MAX_QUEUED = 60;

/** What the players need to save progress for an episode of the queue. */
export interface QueuedEpisodeInfo {
    url: string;
    title: string;
    info: PlayerContentInfo;
}

function enabled(): boolean {
    try {
        const w = window as unknown as {
            __STREAMBROS_DESKTOP?: boolean;
            TvShell?: { postMessage?: unknown };
        };
        // The Windows app (VLC plays the rest of the season) and the Fire TV app (its player offers
        // "Next episode"); each has its own switch.
        if (w.__STREAMBROS_DESKTOP)
            return localStorage.getItem('vlc-next-episode') !== 'off';
        if (typeof w.TvShell?.postMessage === 'function')
            return localStorage.getItem('native-next-episode') !== 'off';
        return false;
    } catch {
        return false;
    }
}

/** The episodes after `current` in its season (empty when it is the last one or the season is unknown). */
export function episodesAfter<T extends { id: string | number }>(
    seasons: Record<string, readonly T[]> | null | undefined,
    current: T
): T[] {
    for (const episodes of Object.values(seasons ?? {})) {
        const at = episodes.findIndex(
            (episode) => Number(episode.id) === Number(current.id)
        );
        if (at >= 0) return episodes.slice(at + 1, at + 1 + MAX_QUEUED);
    }
    return [];
}

/** Remembers the queue for the launcher; clears it when there is nothing to queue. */
export function publishEpisodeQueue(url: string, next: string[]): void {
    if (!enabled()) return;
    const queue: DesktopEpisodeQueue | null =
        url && next.length ? { url, next } : null;
    (window as unknown as { __tvEpisodeQueue?: DesktopEpisodeQueue | null }).__tvEpisodeQueue =
        queue;
}

/**
 * The queued episodes' identities, by the last part of their link, for the shell players: when one of them
 * plays on to the next episode, the page can still save where the viewer is (web-player-activity.ts reads this).
 */
export function publishEpisodeInfos(entries: QueuedEpisodeInfo[]): void {
    if (!enabled()) return;
    const byTail: Record<string, QueuedEpisodeInfo> = {};
    for (const entry of entries.slice(0, MAX_QUEUED)) {
        const tail = (entry.url.split('?')[0].split('/').pop() ?? '').trim();
        if (tail) byTail[tail] = entry;
    }
    (window as unknown as { __tvEpisodeInfos?: unknown }).__tvEpisodeInfos =
        byTail;
}
