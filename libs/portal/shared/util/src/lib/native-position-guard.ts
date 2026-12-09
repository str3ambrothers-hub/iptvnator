/**
 * The TV shell plays movies and episodes in its own player and reports where the viewer stopped. The page's
 * own (silenced) player for the same title wakes up when the shell hands the screen back and would save the
 * position it started from over the newer one. Once the shell has reported a title, the page's player must
 * not save it again until a new playback of that title starts.
 */
const owned = new Set<string>();

const keyOf = (
    playlistId: string | undefined,
    contentType: string,
    contentXtreamId: number
): string => `${playlistId ?? ''}:${contentType}:${contentXtreamId}`;

export function markNativePosition(position: {
    playlistId?: string;
    contentType: string;
    contentXtreamId: number;
}): void {
    owned.add(
        keyOf(position.playlistId, position.contentType, position.contentXtreamId)
    );
}

export function releaseNativePosition(position: {
    playlistId?: string;
    contentType: string;
    contentXtreamId: number;
}): void {
    owned.delete(
        keyOf(position.playlistId, position.contentType, position.contentXtreamId)
    );
}

export function nativeOwnsPosition(position: {
    playlistId?: string;
    contentType: string;
    contentXtreamId: number;
}): boolean {
    return owned.has(
        keyOf(position.playlistId, position.contentType, position.contentXtreamId)
    );
}
