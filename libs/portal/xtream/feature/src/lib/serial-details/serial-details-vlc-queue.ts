/**
 * Windows app only: tells the app's VLC launcher which episodes follow the one that was just picked, so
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

function enabled(): boolean {
    try {
        return (
            !!(window as unknown as { __STREAMBROS_DESKTOP?: boolean })
                .__STREAMBROS_DESKTOP &&
            localStorage.getItem('vlc-next-episode') !== 'off'
        );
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
