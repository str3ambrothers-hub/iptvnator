import { categoryPrefix, groupByPrefix } from './category-groups';

describe('category groups', () => {
    it('finds the country / language prefix', () => {
        expect(categoryPrefix('USA | News')).toBe('USA');
        expect(categoryPrefix('|EN| Kids')).toBe('EN');
        expect(categoryPrefix('[EN] Kids')).toBe('EN');
        expect(categoryPrefix('Canada - Sports')).toBe('Canada');
        expect(categoryPrefix('USA Sports')).toBe('USA');
        expect(categoryPrefix('Premier League')).toBe('');
        expect(categoryPrefix('Sports')).toBe('');
        expect(categoryPrefix(null)).toBe('');
    });

    it('groups by prefix, case-insensitively, with the rest in Other', () => {
        const names = ['USA | News', 'Canada - Sports', 'USA | Sports', 'Kids', 'canada - Movies', 'UK | Docs'];
        const groups = groupByPrefix(names, (n) => n);
        expect(groups.map((g) => g.label)).toEqual(['USA', 'Canada', 'Other']);
        expect(groups[0].items).toEqual(['USA | News', 'USA | Sports']);
        expect(groups[1].items).toEqual(['Canada - Sports', 'canada - Movies']);
        expect(groups[2].items).toEqual(['Kids', 'UK | Docs']);
    });
});
