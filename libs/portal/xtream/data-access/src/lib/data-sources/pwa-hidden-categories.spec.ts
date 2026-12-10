import {
    HIDDEN_CATEGORIES_KILL_SWITCH_KEY,
    readHiddenCategories,
    writeHiddenCategories,
} from './pwa-hidden-categories';

function docWith(store: Record<string, string>): Document {
    const storage = {
        getItem: (k: string) => (k in store ? store[k] : null),
        setItem: (k: string, v: string) => {
            store[k] = v;
        },
        removeItem: (k: string) => {
            delete store[k];
        },
    } as unknown as Storage;
    return { defaultView: { localStorage: storage } } as unknown as Document;
}

describe('hidden categories (PWA)', () => {
    it('reads nothing before anything was hidden', () => {
        expect(readHiddenCategories(docWith({}), 'p1', 'movies').size).toBe(0);
    });

    it('round-trips the ids as text, per playlist and type', () => {
        const doc = docWith({});
        expect(writeHiddenCategories(doc, 'p1', 'movies', [5, '7'])).toBe(true);
        expect([...readHiddenCategories(doc, 'p1', 'movies')].sort()).toEqual(['5', '7']);
        expect(readHiddenCategories(doc, 'p1', 'series').size).toBe(0);
        expect(readHiddenCategories(doc, 'p2', 'movies').size).toBe(0);
    });

    it('an empty list clears the saved set', () => {
        const store: Record<string, string> = {};
        const doc = docWith(store);
        writeHiddenCategories(doc, 'p1', 'live', [1]);
        writeHiddenCategories(doc, 'p1', 'live', []);
        expect(Object.keys(store)).toEqual([]);
    });

    it('ignores damaged storage', () => {
        const doc = docWith({ 'xtream-hidden-categories:p1:live': '{not json' });
        expect(readHiddenCategories(doc, 'p1', 'live').size).toBe(0);
        const doc2 = docWith({ 'xtream-hidden-categories:p1:live': '{"a":1}' });
        expect(readHiddenCategories(doc2, 'p1', 'live').size).toBe(0);
    });

    it('the kill switch hides nothing', () => {
        const doc = docWith({});
        writeHiddenCategories(doc, 'p1', 'live', [1]);
        doc.defaultView!.localStorage.setItem(HIDDEN_CATEGORIES_KILL_SWITCH_KEY, 'off');
        expect(readHiddenCategories(doc, 'p1', 'live').size).toBe(0);
    });

    it('reports a failed save when storage is missing', () => {
        expect(writeHiddenCategories(null, 'p1', 'live', [1])).toBe(false);
    });
});
