import { ChangeDetectionStrategy, Component, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';

interface SizeChoice<T> {
    value: T;
    label: string;
}

const SCREEN_SIZES: SizeChoice<number>[] = [
    { value: 1280, label: 'Normal' },
    { value: 960, label: 'Large' },
    { value: 800, label: 'Extra large' },
    { value: 640, label: 'Huge' },
];
const SCALES: SizeChoice<number>[] = [
    { value: 1, label: 'Normal' },
    { value: 1.25, label: 'Large' },
    { value: 1.5, label: 'Extra large' },
];
const ICON_KEY = 'streambros-icon-scale';
const CATEGORY_KEY = 'streambros-cat-scale';

type TvShellApi = { applyScales?: () => void };

function readScale(key: string): number {
    try {
        const value = parseFloat(localStorage.getItem(key) ?? '');
        return SCALES.some((choice) => choice.value === value) ? value : 1;
    } catch {
        return 1;
    }
}

/**
 * Fire TV app only (the "Layout" page of Settings): how big the screen, the icons and the category lists are, for
 * clients who find the small ones hard to see. The screen size is the app's page width (the app loads the page
 * again at the new width); icon and category-list size are applied by tv.js from what is stored here.
 */
@Component({
    selector: 'app-settings-fire-tv-layout-section',
    imports: [MatButtonModule],
    changeDetection: ChangeDetectionStrategy.OnPush,
    styles: [
        ':host { display: contents; }',
        '.size-choices { display: flex; flex-wrap: wrap; gap: 8px; }',
        '.size-choices button[aria-pressed="true"] { font-weight: 700; }',
    ],
    template: `
        <section class="settings-group" id="layout">
            <header class="settings-group__header">
                <h2>Layout</h2>
                <p>
                    Make everything bigger if the screen is hard to read from
                    the couch.
                </p>
            </header>

            <section class="settings-section">
                <div class="settings-card">
                    <div class="setting-item setting-item--full-control">
                        <div class="setting-item__meta">
                            <h4>Screen size</h4>
                            <p>
                                Everything on the page: text, pictures and
                                menus. The page reloads when you change it.
                            </p>
                        </div>
                        <div class="setting-item__control size-choices">
                            @for (choice of screenSizes; track choice.value) {
                                <button
                                    type="button"
                                    mat-stroked-button
                                    [attr.aria-pressed]="screen() === choice.value"
                                    (click)="chooseScreen(choice.value)"
                                >
                                    {{ choice.label }}
                                </button>
                            }
                        </div>
                    </div>

                    <div class="setting-item setting-item--full-control">
                        <div class="setting-item__meta">
                            <h4>Icon size</h4>
                            <p>The icons in the left menu and on the buttons.</p>
                        </div>
                        <div class="setting-item__control size-choices">
                            @for (choice of scales; track choice.value) {
                                <button
                                    type="button"
                                    mat-stroked-button
                                    [attr.aria-pressed]="icons() === choice.value"
                                    (click)="chooseIcons(choice.value)"
                                >
                                    {{ choice.label }}
                                </button>
                            }
                        </div>
                    </div>

                    <div class="setting-item setting-item--full-control">
                        <div class="setting-item__meta">
                            <h4>Category list size</h4>
                            <p>
                                The category names in Movies and Series, and in
                                the Manage categories window.
                            </p>
                        </div>
                        <div class="setting-item__control size-choices">
                            @for (choice of scales; track choice.value) {
                                <button
                                    type="button"
                                    mat-stroked-button
                                    [attr.aria-pressed]="categories() === choice.value"
                                    (click)="chooseCategories(choice.value)"
                                >
                                    {{ choice.label }}
                                </button>
                            }
                        </div>
                    </div>
                </div>
            </section>
        </section>
    `,
})
export class SettingsFireTvLayoutSectionComponent {
    readonly screenSizes = SCREEN_SIZES;
    readonly scales = SCALES;

    /** The page width in use now is the width of the page itself (the app sets the viewport to it). */
    readonly screen = signal(nearestScreenSize(window.innerWidth));
    readonly icons = signal(readScale(ICON_KEY));
    readonly categories = signal(readScale(CATEGORY_KEY));

    chooseScreen(width: number): void {
        if (width === this.screen()) return;
        this.screen.set(width);
        post(['setLayoutWidth', width]);
    }

    chooseIcons(scale: number): void {
        this.icons.set(scale);
        store(ICON_KEY, scale);
    }

    chooseCategories(scale: number): void {
        this.categories.set(scale);
        store(CATEGORY_KEY, scale);
    }
}

function nearestScreenSize(width: number): number {
    return SCREEN_SIZES.reduce((best, choice) =>
        Math.abs(choice.value - width) < Math.abs(best.value - width)
            ? choice
            : best
    ).value;
}

function store(key: string, scale: number): void {
    try {
        localStorage.setItem(key, String(scale));
    } catch {
        /* no storage: the change just does not last */
    }
    (globalThis as { __tvShell?: TvShellApi }).__tvShell?.applyScales?.();
}

function post(message: unknown[]): void {
    try {
        (
            globalThis as {
                TvShell?: { postMessage?: (json: string) => void };
            }
        ).TvShell?.postMessage?.(JSON.stringify(message));
    } catch {
        /* no bridge */
    }
}
