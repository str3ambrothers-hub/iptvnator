/**
 * Hide / show categories in the PWA (Fire TV, phone and Windows shells, TV browsers). The Electron app keeps a
 * `hidden` flag in SQLite; the PWA has no database, so the hidden ids are kept per playlist and content type in
 * localStorage. Hidden is not locked: a hidden category only drops out of the lists and search, and an item the
 * owner favorited stays in Favorites. Kill switch: `localStorage['category-hide'] = 'off'`.
 */
export const HIDDEN_CATEGORIES_KILL_SWITCH_KEY = 'category-hide';

export type HiddenCategoryType = 'live' | 'movies' | 'series';

function storageOf(doc: Document | null): Storage | null {
    try {
        return doc?.defaultView?.localStorage ?? null;
    } catch {
        return null;
    }
}

export function isHidingEnabled(doc: Document | null): boolean {
    try {
        return storageOf(doc)?.getItem(HIDDEN_CATEGORIES_KILL_SWITCH_KEY) !== 'off';
    } catch {
        return true;
    }
}

export function hiddenCategoriesKey(
    playlistId: string,
    type: HiddenCategoryType
): string {
    return `xtream-hidden-categories:${playlistId}:${type}`;
}

/** The ids (as text) of the hidden categories; empty when none, when storage is unavailable or the switch is off. */
export function readHiddenCategories(
    doc: Document | null,
    playlistId: string,
    type: HiddenCategoryType
): ReadonlySet<string> {
    if (!isHidingEnabled(doc)) return new Set();
    try {
        const raw = storageOf(doc)?.getItem(
            hiddenCategoriesKey(playlistId, type)
        );
        if (!raw) return new Set();
        const parsed: unknown = JSON.parse(raw);
        if (!Array.isArray(parsed)) return new Set();
        return new Set(
            parsed
                .filter(
                    (id): id is string | number =>
                        typeof id === 'string' || typeof id === 'number'
                )
                .map((id) => String(id))
        );
    } catch {
        return new Set();
    }
}

/** Replaces the hidden set; false when it could not be saved. */
export function writeHiddenCategories(
    doc: Document | null,
    playlistId: string,
    type: HiddenCategoryType,
    ids: ReadonlyArray<string | number>
): boolean {
    try {
        const storage = storageOf(doc);
        if (!storage) return false;
        const key = hiddenCategoriesKey(playlistId, type);
        if (ids.length === 0) {
            storage.removeItem(key);
        } else {
            storage.setItem(key, JSON.stringify(ids.map((id) => String(id))));
        }
        return true;
    } catch {
        return false;
    }
}
