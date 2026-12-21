import { ChangeDetectionStrategy, Component, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';

const AUTO_KEY = 'streambros-auto-update';

/**
 * Fire TV and phone apps, inside Settings > General: "Check for updates" and "look for a newer version when the app opens".
 * The app does the work (it downloads the new build and opens Android's installer); this only asks it to.
 */
@Component({
    selector: 'app-settings-fire-tv-updates-card',
    imports: [MatButtonModule, MatSlideToggleModule],
    changeDetection: ChangeDetectionStrategy.OnPush,
    styles: [':host { display: contents; }'],
    template: `
        <section class="settings-section">
            <div class="settings-section__header">
                <h3>App updates</h3>
            </div>
            <div class="settings-card">
                <div class="setting-item">
                    <div class="setting-item__meta">
                        <h4>Check for updates</h4>
                        <p>
                            Looks for a newer version of StreamBros and offers
                            to install it.
                        </p>
                    </div>
                    <div class="setting-item__control">
                        <button
                            type="button"
                            mat-flat-button
                            (click)="check()"
                            data-test-id="fire-tv-check-update"
                        >
                            Check for updates
                        </button>
                    </div>
                </div>
                <div class="setting-item">
                    <div class="setting-item__meta">
                        <h4 id="fire-tv-auto-update-label">
                            Look for updates when the app opens
                        </h4>
                        <p>
                            You are asked before anything is installed.
                        </p>
                    </div>
                    <div class="setting-item__control setting-item__toggle">
                        <mat-slide-toggle
                            [checked]="auto()"
                            (change)="setAuto($event.checked)"
                            aria-labelledby="fire-tv-auto-update-label"
                            data-test-id="fire-tv-auto-update"
                        ></mat-slide-toggle>
                    </div>
                </div>
            </div>
        </section>
    `,
})
export class SettingsFireTvUpdatesCardComponent {
    readonly auto = signal(readAuto());

    check(): void {
        post(['checkUpdate']);
    }

    setAuto(on: boolean): void {
        this.auto.set(on);
        try {
            localStorage.setItem(AUTO_KEY, on ? 'on' : 'off');
        } catch {
            /* no storage */
        }
        post(['setAutoUpdate', on]);
    }
}

function readAuto(): boolean {
    try {
        return localStorage.getItem(AUTO_KEY) !== 'off';
    } catch {
        return true;
    }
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
