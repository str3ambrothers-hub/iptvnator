import { ChangeDetectionStrategy, Component, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';

const AUTO_KEY = 'win-update';

type WindowsShell = { checkUpdate?: () => void };

/** True only in the Windows app (its shell script sets the flag before the page starts). */
export function isWindowsApp(): boolean {
    return (
        (globalThis as { __STREAMBROS_DESKTOP?: boolean })
            .__STREAMBROS_DESKTOP === true
    );
}

/**
 * Windows app only, inside Settings > General: "Check for updates" and "look for a newer version when the app opens".
 * The app does the work (it downloads the new installer, checks it and runs it); this only asks it to.
 */
@Component({
    selector: 'app-settings-windows-updates-card',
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
                            to install it. The app closes and opens again by
                            itself.
                        </p>
                    </div>
                    <div class="setting-item__control">
                        <button
                            type="button"
                            mat-flat-button
                            (click)="check()"
                            data-test-id="windows-check-update"
                        >
                            Check for updates
                        </button>
                    </div>
                </div>
                <div class="setting-item">
                    <div class="setting-item__meta">
                        <h4 id="windows-auto-update-label">
                            Look for updates when the app opens
                        </h4>
                        <p>You are asked before anything is installed.</p>
                    </div>
                    <div class="setting-item__control setting-item__toggle">
                        <mat-slide-toggle
                            [checked]="auto()"
                            (change)="setAuto($event.checked)"
                            aria-labelledby="windows-auto-update-label"
                            data-test-id="windows-auto-update"
                        ></mat-slide-toggle>
                    </div>
                </div>
            </div>
        </section>
    `,
})
export class SettingsWindowsUpdatesCardComponent {
    readonly auto = signal(readAuto());

    check(): void {
        (globalThis as { __tvShell?: WindowsShell }).__tvShell?.checkUpdate?.();
    }

    setAuto(on: boolean): void {
        this.auto.set(on);
        try {
            // Same switch the shell script reads: 'off' stops the automatic look.
            localStorage.setItem(AUTO_KEY, on ? 'on' : 'off');
        } catch {
            /* no storage */
        }
    }
}

function readAuto(): boolean {
    try {
        return localStorage.getItem(AUTO_KEY) !== 'off';
    } catch {
        return true;
    }
}
