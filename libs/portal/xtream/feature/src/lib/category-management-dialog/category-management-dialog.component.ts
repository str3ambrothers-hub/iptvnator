import {
    ChangeDetectionStrategy,
    Component,
    computed,
    effect,
    inject,
    OnInit,
    signal,
} from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCheckboxModule } from '@angular/material/checkbox';
import {
    MAT_DIALOG_DATA,
    MatDialogModule,
    MatDialogRef,
} from '@angular/material/dialog';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { TranslatePipe, TranslateService } from '@ngx-translate/core';
import {
    STREAMING_CATEGORY_ID_BASE,
    STREAMING_GENRE_ID_BASE,
    STREAMING_GENRE_ID_STRIDE,
    XTREAM_DATA_SOURCE,
} from '@iptvnator/portal/xtream/data-access';
import {
    DatabaseService,
    ParentalLockService,
    RuntimeCapabilitiesService,
    XCategoryFromDb,
} from '@iptvnator/services';
import { createLogger } from '@iptvnator/portal/shared/util';
import { foldSearchText } from '@iptvnator/shared/interfaces';
import { groupByPrefix } from './category-groups';
import {
    DialogFooterDirective,
    DialogShellComponent,
} from '@iptvnator/ui/components';

const PLATFORMS_GROUP = 'platforms';
const OTHER_GROUP = 'other';

export interface CategoryManagementDialogData {
    playlistId: string;
    contentType: 'live' | 'vod' | 'series';
    itemCounts: Map<number, number>;
}

interface CategoryWithSelection extends XCategoryFromDb {
    selected: boolean;
    /** Parental lock draft; only rendered while the lock is enabled. */
    lockedDraft: boolean;
}

@Component({
    selector: 'app-category-management-dialog',
    imports: [
        DialogFooterDirective,
        DialogShellComponent,
        MatDialogModule,
        MatButtonModule,
        MatCheckboxModule,
        MatIconModule,
        MatProgressSpinnerModule,
        MatTooltipModule,
        TranslatePipe,
    ],
    templateUrl: './category-management-dialog.component.html',
    styleUrl: './category-management-dialog.component.scss',
    changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CategoryManagementDialogComponent implements OnInit {
    private readonly dbService = inject(DatabaseService);
    private readonly dataSource = inject(XTREAM_DATA_SOURCE);
    private readonly runtime = inject(RuntimeCapabilitiesService);
    private readonly parentalLock = inject(ParentalLockService);
    /**
     * Hide/show is SQLite-backed and Electron-only; the PWA data source lists
     * its raw categories so the lock toggles still have candidates there.
     */
    readonly supportsVisibility =
        this.runtime.supportsXtreamSqliteDataSource ||
        this.dataSource.supportsCategoryVisibility?.() === true;
    private readonly snackBar = inject(MatSnackBar);
    private readonly translate = inject(TranslateService);
    private readonly dialogRef = inject(
        MatDialogRef<CategoryManagementDialogComponent>
    );
    readonly data = inject<CategoryManagementDialogData>(MAT_DIALOG_DATA);
    private readonly logger = createLogger('CategoryManagementDialog');

    /** Lock toggles exist only while the parental lock feature is on. */
    /**
     * Lock toggles, only once the lock store has been read: a draft built
     * from the empty fail-closed snapshot would, if storage recovered by
     * Save, replace the real locks with nothing.
     */
    readonly showLocks = signal(false);
    readonly lockedCount = computed(
        () => this.categories().filter((c) => c.lockedDraft).length
    );

    readonly isLoading = signal(true);
    readonly isSaving = signal(false);
    readonly categories = signal<CategoryWithSelection[]>([]);
    readonly searchTerm = signal('');

    readonly filteredCategories = computed(() => {
        const term = foldSearchText(this.searchTerm());
        if (!term) return this.categories();
        return this.categories().filter((c) =>
            foldSearchText(c.name).includes(term)
        );
    });

    /**
     * Live TV only: the listed categories grouped by country / language prefix ("USA | News" -> USA). Movies and
     * Series are already sorted by platform, so they stay one plain list.
     */
    readonly groups = computed(() => {
        if (this.data.contentType === 'live') {
            return groupByPrefix(this.filteredCategories(), (c) => c.name);
        }
        // Movies / Series: the same two parts as the browsing list: the streaming platforms, then the provider's own categories.
        const all = this.filteredCategories();
        // A platform shows when it, or one of its genres, matches the search.
        const shown = new Set(all.map((c) => c.id));
        const platforms = this.categories().filter(
            (c) =>
                this.isPlatform(c) &&
                (shown.has(c.id) ||
                    this.categories().some(
                        (g) =>
                            this.genreOf(g, c) && shown.has(g.id)
                    ))
        );
        if (platforms.length === 0) {
            return [{ key: '', label: '', items: all }].filter(
                (group) => group.items.length > 0
            );
        }
        return [
            {
                key: PLATFORMS_GROUP,
                label: 'Streaming platforms',
                items: platforms,
            },
            {
                key: OTHER_GROUP,
                label: 'Other categories',
                items: all.filter(
                    (c) => !this.isPlatform(c) && !this.isGenre(c)
                ),
            },
        ].filter((group) => group.items.length > 0);
    });

    /** A streaming platform entry (Netflix, ...): hidden or shown here, never locked (its titles follow the provider's categories). */
    isPlatform(category: { xtream_id: number }): boolean {
        return (
            category.xtream_id >= STREAMING_CATEGORY_ID_BASE &&
            category.xtream_id < STREAMING_GENRE_ID_BASE
        );
    }

    /** A genre inside a platform ("Action" under Netflix): hidden or shown on its own. */
    isGenre(category: { xtream_id: number }): boolean {
        return category.xtream_id >= STREAMING_GENRE_ID_BASE;
    }

    private genreOf(
        genre: { xtream_id: number },
        platform: { xtream_id: number }
    ): boolean {
        return (
            this.isGenre(genre) &&
            STREAMING_CATEGORY_ID_BASE +
                Math.floor(
                    (genre.xtream_id - STREAMING_GENRE_ID_BASE) /
                        STREAMING_GENRE_ID_STRIDE
                ) ===
                platform.xtream_id
        );
    }

    /** The platform's genres that match the search (all of them without one). */
    genresOf(platform: CategoryWithSelection): CategoryWithSelection[] {
        const shown = new Set(this.filteredCategories().map((c) => c.id));
        const term = this.searchTerm().trim();
        const platformMatches = shown.has(platform.id);
        return this.categories().filter(
            (g) =>
                this.genreOf(g, platform) &&
                (!term || platformMatches || shown.has(g.id))
        );
    }

    /** Platforms the owner opened to see their genres. */
    readonly openPlatforms = signal<ReadonlySet<number>>(new Set());

    isPlatformOpen(platform: CategoryWithSelection): boolean {
        return (
            this.searchTerm().trim() !== '' ||
            this.openPlatforms().has(platform.xtream_id)
        );
    }

    togglePlatformOpen(platform: CategoryWithSelection, event?: Event): void {
        event?.stopPropagation();
        this.openPlatforms.update((open) => {
            const next = new Set(open);
            if (!next.delete(platform.xtream_id)) next.add(platform.xtream_id);
            return next;
        });
    }

    /** Group header rows of the platforms part carry no lock toggle. */
    isPlatformGroup(key: string): boolean {
        return key === PLATFORMS_GROUP;
    }

    readonly selectedCount = computed(
        () => this.categories().filter((c) => c.selected).length
    );

    readonly totalCount = computed(() => this.categories().length);

    readonly filteredSelectedCount = computed(
        () => this.filteredCategories().filter((c) => c.selected).length
    );

    readonly allFilteredSelected = computed(
        () =>
            this.filteredCategories().length > 0 &&
            this.filteredSelectedCount() === this.filteredCategories().length
    );

    constructor() {
        // The PIN gate only covers opening: a relock (idle timer, Lock now)
        // while the editor is open must take its locked names and its
        // lock-rewriting Save away too.
        effect(() => {
            if (this.parentalLock.active()) {
                this.dialogRef.close(false);
            }
        });
    }

    async ngOnInit(): Promise<void> {
        await this.loadCategories();
    }

    private async loadCategories(): Promise<void> {
        try {
            const type = this.getDbType();
            this.showLocks.set(
                this.parentalLock.enabled() &&
                    (await this.parentalLock.ensureLocksReadable())
            );
            const allCategories = await this.waitForCategories(type);
            // The renderer's lock store is authoritative; the row's `locked`
            // column is only its SQLite mirror.
            const lockedIds = new Set(
                this.parentalLock.lockedXtreamIds(this.data.playlistId, type)
            );
            this.categories.set(
                allCategories.map((c) => ({
                    ...c,
                    selected: !c.hidden,
                    lockedDraft: lockedIds.has(c.xtream_id),
                }))
            );
        } catch (error) {
            this.logger.error('Error loading categories', error);
        } finally {
            this.isLoading.set(false);
        }
    }

    private async waitForCategories(
        type: 'live' | 'movies' | 'series'
    ): Promise<XCategoryFromDb[]> {
        const retryDeadlineMs = Date.now() + 10000;
        const expectedCategoryCount = this.data.itemCounts.size;

        while (true) {
            const categories = await this.dataSource.getAllCategories(
                this.data.playlistId,
                type
            );

            if (
                categories.length > 0 ||
                expectedCategoryCount === 0 ||
                Date.now() >= retryDeadlineMs
            ) {
                return categories;
            }

            await new Promise((resolve) => setTimeout(resolve, 250));
        }
    }

    clearSearch(): void {
        this.searchTerm.set('');
    }

    getItemCount(category: CategoryWithSelection): number {
        const categoryId = Number(category.id);
        return this.data.itemCounts.get(categoryId) ?? 0;
    }

    private getDbType(): 'live' | 'movies' | 'series' {
        switch (this.data.contentType) {
            case 'live':
                return 'live';
            case 'vod':
                return 'movies';
            case 'series':
                return 'series';
        }
    }

    toggleCategory(category: CategoryWithSelection): void {
        this.categories.update((cats) =>
            cats.map((c) =>
                c.id === category.id ? { ...c, selected: !c.selected } : c
            )
        );
    }

    /** Group lines the user opened (Live TV). Every group starts closed; a search opens the ones with matches. */
    readonly openGroups = signal<ReadonlySet<string>>(
        new Set(this.data.contentType === 'live' ? [] : [PLATFORMS_GROUP])
    );

    isGroupOpen(key: string): boolean {
        return (
            (key === '' && this.groups().length === 1) ||
            this.searchTerm().trim() !== '' ||
            this.openGroups().has(key)
        );
    }

    toggleGroupOpen(key: string): void {
        this.openGroups.update((open) => {
            const next = new Set(open);
            if (!next.delete(key)) next.add(key);
            return next;
        });
    }

    groupSelectedCount(items: readonly CategoryWithSelection[]): number {
        return items.filter((c) => c.selected).length;
    }

    groupLockedCount(items: readonly CategoryWithSelection[]): number {
        return items.filter((c) => c.lockedDraft).length;
    }

    /** Ticks the whole group, or unticks it when every category in it is ticked. */
    toggleGroupSelection(items: readonly CategoryWithSelection[]): void {
        // A platform's genres follow the platform when the whole platforms group is ticked or unticked.
        const withGenres: CategoryWithSelection[] = [...items];
        for (const platform of items) {
            if (!this.isPlatform(platform)) continue;
            for (const genre of this.categories()) {
                if (this.genreOf(genre, platform)) withGenres.push(genre);
            }
        }
        const ids = new Set(withGenres.map((c) => c.id));
        const select = this.groupSelectedCount(withGenres) !== withGenres.length;
        this.categories.update((cats) =>
            cats.map((c) => (ids.has(c.id) ? { ...c, selected: select } : c))
        );
    }

    /** Locks the whole group, or unlocks it when every category in it is locked. */
    toggleGroupLock(
        items: readonly CategoryWithSelection[],
        event?: Event
    ): void {
        event?.stopPropagation();
        const ids = new Set(items.map((c) => c.id));
        const lock = this.groupLockedCount(items) !== items.length;
        this.categories.update((cats) =>
            cats.map((c) => (ids.has(c.id) ? { ...c, lockedDraft: lock } : c))
        );
    }

    toggleLock(category: CategoryWithSelection, event?: Event): void {
        event?.stopPropagation();
        this.categories.update((cats) =>
            cats.map((c) =>
                c.id === category.id ? { ...c, lockedDraft: !c.lockedDraft } : c
            )
        );
    }

    selectAll(): void {
        this.setFilteredSelection(true);
    }

    deselectAll(): void {
        this.setFilteredSelection(false);
    }

    private setFilteredSelection(selected: boolean): void {
        const ids = new Set(this.filteredCategories().map((c) => c.id));
        this.categories.update((cats) =>
            cats.map((c) => (ids.has(c.id) ? { ...c, selected } : c))
        );
    }

    async save(): Promise<void> {
        this.isSaving.set(true);
        try {
            const categories = this.categories();
            try {
                await this.saveVisibility(categories);
            } catch (error) {
                this.logger.error('Error saving category visibility', error);
                this.showSaveFailure(
                    this.translate.instant(
                        'XTREAM.CATEGORY_MANAGEMENT.SAVE_FAILED'
                    )
                );
                return;
            }
            if (!(await this.saveLocks(categories))) {
                this.showSaveFailure(
                    this.translate.instant('PARENTAL_LOCK.SAVE_FAILED')
                );
                return;
            }
            this.dialogRef.close(true);
        } finally {
            this.isSaving.set(false);
        }
    }

    private async saveVisibility(
        categories: CategoryWithSelection[]
    ): Promise<void> {
        if (!this.supportsVisibility) {
            return;
        }
        // The PWA keeps the hidden ids itself (no SQLite there).
        if (
            !this.runtime.supportsXtreamSqliteDataSource &&
            this.dataSource.setHiddenCategories
        ) {
            const saved = await this.dataSource.setHiddenCategories(
                this.data.playlistId,
                this.getDbType(),
                categories.filter((c) => !c.selected).map((c) => c.xtream_id)
            );
            if (!saved) {
                throw new Error('Saving category visibility failed.');
            }
            return;
        }
        const toHide = categories.filter((c) => !c.selected).map((c) => c.id);
        const toShow = categories.filter((c) => c.selected).map((c) => c.id);
        if (toHide.length > 0) {
            if (
                !(await this.dbService.updateCategoryVisibility(
                    toHide,
                    true,
                    true
                ))
            )
                throw new Error('Saving explicit category visibility failed.');
        }
        if (toShow.length > 0) {
            if (
                !(await this.dbService.updateCategoryVisibility(
                    toShow,
                    false,
                    true
                ))
            )
                throw new Error('Saving explicit category visibility failed.');
        }
    }

    /** False only when a lock write was attempted and did not persist. */
    private async saveLocks(
        categories: CategoryWithSelection[]
    ): Promise<boolean> {
        // A relock while the visibility writes ran closed the dialog: its
        // lock draft is dropped. The lock store refuses a removal that
        // still commits after a relock (it checks at commit time).
        if (!this.showLocks() || this.parentalLock.active()) {
            return true;
        }
        try {
            const saved = await this.parentalLock.setXtreamLocks(
                this.data.playlistId,
                this.getDbType(),
                categories.filter((c) => c.lockedDraft).map((c) => c.xtream_id)
            );
            if (!saved) {
                this.logger.error('Category locks were not saved');
            }
            return saved;
        } catch (error) {
            this.logger.error('Error saving category locks', error);
            return false;
        }
    }

    private showSaveFailure(message: string): void {
        this.snackBar.open(message, this.translate.instant('CLOSE'), {
            duration: 3000,
        });
    }

    cancel(): void {
        this.dialogRef.close(false);
    }
}
