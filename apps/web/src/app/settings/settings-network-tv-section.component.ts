import {
    ChangeDetectionStrategy,
    Component,
    OnInit,
    signal,
} from '@angular/core';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';

interface LanState {
    on: boolean;
    active: boolean;
    urls: string[];
}

/**
 * Windows app only: lets a TV on the home network open StreamBros in its own browser.
 * The setting is kept by the app (a file next to its data) and applies the next time StreamBros starts.
 * Kill switch: localStorage['desktop-lan-setting'] = 'off' hides it.
 */
@Component({
    selector: 'app-settings-network-tv-section',
    imports: [MatSlideToggleModule],
    changeDetection: ChangeDetectionStrategy.OnPush,
    template: `
        @if (visible) {
            <section class="settings-section">
                <div class="settings-section__header">
                    <h3>TV on my network</h3>
                </div>
                <div class="settings-card">
                    <div class="setting-item" data-setting-id="desktop-lan">
                        <div class="setting-item__meta">
                            <h4 id="desktop-lan-label">
                                Let other devices on my network open StreamBros
                            </h4>
                            <p>
                                Lets a TV on this home network open the app in
                                its web browser, using this computer. Anyone on
                                your network can open it while this is on, and
                                this computer must stay on. Each device signs in
                                on its own.
                            </p>
                        </div>
                        <div class="setting-item__control setting-item__toggle">
                            <mat-slide-toggle
                                [checked]="state().on"
                                (change)="set($event.checked)"
                                aria-labelledby="desktop-lan-label"
                                data-test-id="desktop-lan-toggle"
                            ></mat-slide-toggle>
                        </div>
                    </div>
                    @if (state().on) {
                        <div class="setting-item" data-setting-id="desktop-lan-address">
                            <div class="setting-item__meta">
                                @if (!state().active) {
                                    <h4>Close StreamBros and open it again</h4>
                                    <p>The change starts the next time the app opens.</p>
                                } @else if (state().urls.length) {
                                    <h4>Type this into the TV's browser</h4>
                                    <p data-test-id="desktop-lan-urls">
                                        {{ state().urls.join('   or   ') }}
                                    </p>
                                } @else {
                                    <h4>No home network found</h4>
                                    <p>
                                        Connect this computer to the same
                                        Wi-Fi or cable network as the TV.
                                    </p>
                                }
                            </div>
                        </div>
                    } @else if (state().active) {
                        <div class="setting-item">
                            <div class="setting-item__meta">
                                <h4>Close StreamBros and open it again</h4>
                                <p>It stops listening on the network the next time the app opens.</p>
                            </div>
                        </div>
                    }
                    @if (failed()) {
                        <div class="setting-item">
                            <div class="setting-item__meta">
                                <p>The setting could not be saved.</p>
                            </div>
                        </div>
                    }
                </div>
            </section>
        }
    `,
    styles: [':host { display: contents; }'],
})
export class SettingsNetworkTvSectionComponent implements OnInit {
    readonly visible = (() => {
        try {
            return (
                !!(window as unknown as { __STREAMBROS_DESKTOP?: boolean })
                    .__STREAMBROS_DESKTOP &&
                localStorage.getItem('desktop-lan-setting') !== 'off'
            );
        } catch {
            return false;
        }
    })();
    readonly state = signal<LanState>({ on: false, active: false, urls: [] });
    readonly failed = signal(false);

    ngOnInit(): void {
        if (this.visible) void this.call('status=1');
    }

    set(on: boolean): void {
        void this.call(`on=${on ? 1 : 0}`);
    }

    private async call(query: string): Promise<void> {
        try {
            const reply = await fetch(`/api/desktop-lan?${query}`, {
                cache: 'no-store',
            });
            const body = (await reply.json()) as Partial<LanState> & {
                ok?: boolean;
            };
            if (!reply.ok || body.ok === false) throw new Error('not saved');
            this.state.set({
                on: !!body.on,
                active: !!body.active,
                urls: body.urls ?? [],
            });
            this.failed.set(false);
        } catch {
            this.failed.set(true);
        }
    }
}
