/**
 * Groups category names by their country / language prefix ("USA | News", "USA | Sports" -> USA) so a whole
 * country can be ticked, hidden or locked at once. Same rules as the native Live TV screen (LiveTv.categoryPrefix).
 */
const PREFIX_DELIMITED = /^\p{L}{2,12}(?=\s*[|:/\-–—·•»>\])])/u;
const PREFIX_CAPS = /^\p{Lu}{2,4}(?=\s)/u;

export const OTHER_GROUP_KEY = '';

export function categoryPrefix(name: string | null | undefined): string {
    if (!name) return '';
    const s = name.replace(/^[^\p{L}\p{N}]+/u, '').trim();
    return PREFIX_DELIMITED.exec(s)?.[0] ?? PREFIX_CAPS.exec(s)?.[0] ?? '';
}

export interface CategoryGroup<T> {
    /** Lower-cased prefix; {@link OTHER_GROUP_KEY} for the rest. */
    readonly key: string;
    readonly label: string;
    readonly items: T[];
}

function labelOf(prefix: string): string {
    return prefix.length <= 4
        ? prefix.toUpperCase()
        : prefix.charAt(0).toUpperCase() + prefix.slice(1).toLowerCase();
}

/**
 * Groups in the order their first member appears. A prefix with a single category is not a group: those go,
 * with the categories that have no prefix, into a last "Other" group.
 */
export function groupByPrefix<T>(
    items: readonly T[],
    nameOf: (item: T) => string,
    otherLabel = 'Other'
): CategoryGroup<T>[] {
    const byKey = new Map<string, { label: string; items: T[] }>();
    for (const item of items) {
        const prefix = categoryPrefix(nameOf(item));
        const key = prefix.toLowerCase();
        let group = byKey.get(key);
        if (!group) {
            group = { label: labelOf(prefix), items: [] };
            byKey.set(key, group);
        }
        group.items.push(item);
    }
    const out: CategoryGroup<T>[] = [];
    const other: T[] = [];
    for (const [key, group] of byKey) {
        if (key === '' || group.items.length < 2) {
            other.push(...group.items);
        } else {
            out.push({ key, label: group.label, items: group.items });
        }
    }
    if (other.length > 0) {
        out.push({ key: OTHER_GROUP_KEY, label: otherLabel, items: other });
    }
    return out;
}
