import { CommonModule } from '@angular/common';
import {
    Component,
    input,
    output,
    signal,
    computed,
    effect,
    ViewEncapsulation,
    ChangeDetectionStrategy,
} from '@angular/core';
import { FormGroup, ReactiveFormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatTooltipModule } from '@angular/material/tooltip';
import { TranslateModule } from '@ngx-translate/core';
import {
    StreamFormat,
    VideoPlayer,
    reportsPlaybackFailures,
} from '@iptvnator/shared/interfaces';
import { SettingsPlayerOption } from './settings.models';
import { markSectionForCheckOnFormEvents } from './settings-section-form-render';
import { provideFormFieldDefaults } from '@iptvnator/ui/components/form-field-defaults';
import { merge } from 'rxjs';

@Component({
    selector: 'app-settings-playback-section',
    providers: [provideFormFieldDefaults()],
    imports: [
        CommonModule,
        MatButtonModule,
        MatFormFieldModule,
        MatIconModule,
        MatInputModule,
        MatSelectModule,
        MatSlideToggleModule,
        MatTooltipModule,
        ReactiveFormsModule,
        TranslateModule,
    ],
    templateUrl: './settings-playback-section.component.html',
    encapsulation: ViewEncapsulation.None,
    changeDetection: ChangeDetectionStrategy.OnPush,
    styles: [':host { display: contents; }'],
})
export class SettingsPlaybackSectionComponent {
    readonly mpvPlayerArgumentsPlaceholder = [
        '--ontop',
        '--autofit=640x360',
        '--geometry=+80+80',
    ].join('\n');
    readonly vlcPlayerArgumentsPlaceholder = [
        '--video-on-top',
        '--width=640',
        '--height=360',
    ].join('\n');

    readonly form = input.required<FormGroup>();

    /** TV app only: how far ahead the built-in player downloads (kill switch: localStorage['buffer-setting']='off'). */
    readonly showBuffer = (() => {
        try {
            return (
                document.documentElement.classList.contains('tv-shell') &&
                localStorage.getItem('buffer-setting') !== 'off'
            );
        } catch {
            return false;
        }
    })();
    readonly bufferLevel = signal<string>(
        (() => {
            try {
                return localStorage.getItem('player-buffer') || 'normal';
            } catch {
                return 'normal';
            }
        })()
    );
    setBufferLevel(level: string): void {
        this.bufferLevel.set(level);
        try {
            localStorage.setItem('player-buffer', level);
        } catch {
            /* not saved */
        }
    }

    /** Windows app only: which player opens streams (kill switch: localStorage['desktop-player-setting']='off'). */
    readonly showDesktopPlayer = (() => {
        try {
            return (
                !!(window as unknown as { __STREAMBROS_DESKTOP?: boolean })
                    .__STREAMBROS_DESKTOP &&
                localStorage.getItem('desktop-player-setting') !== 'off'
            );
        } catch {
            return false;
        }
    })();
    private readDesktopMode(key: string, fallback = 'auto'): string {
        try {
            const value =
                localStorage.getItem(key) ??
                localStorage.getItem('desktop-player');
            return value === 'vlc' || value === 'builtin' || value === 'auto' ? value : fallback;
        } catch {
            return fallback;
        }
    }
    /** Live TV and Movies/Series each have their own player. */
    readonly desktopPlayerLive = signal<string>(
        this.readDesktopMode('desktop-player-live', 'builtin')
    );
    readonly desktopPlayerVod = signal<string>(
        this.readDesktopMode('desktop-player-vod', 'vlc')
    );
    setDesktopPlayerLive(value: string): void {
        this.desktopPlayerLive.set(value);
        this.saveDesktop('desktop-player-live', value);
    }
    setDesktopPlayerVod(value: string): void {
        this.desktopPlayerVod.set(value);
        this.saveDesktop('desktop-player-vod', value);
    }
    private saveDesktop(key: string, value: string): void {
        try {
            localStorage.setItem(key, value);
        } catch {
            /* not saved */
        }
    }

    /** Where vlc.exe is, when it is not in a usual place. Empty means look in the usual places. */
    readonly vlcPath = signal<string>(
        (() => {
            try {
                return localStorage.getItem('desktop-vlc-path') ?? '';
            } catch {
                return '';
            }
        })()
    );
    readonly vlcStatus = signal<string>('');
    /** Extra VLC options (full screen, subtitles off, audio language...). The app checks them against a safe list. */
    readonly vlcArgs = signal<string>(
        (() => {
            try {
                return localStorage.getItem('desktop-vlc-args') ?? '';
            } catch {
                return '';
            }
        })()
    );
    readonly vlcArgsStatus = signal<string>('');
    setVlcArgs(value: string): void {
        const trimmed = value.trim();
        this.vlcArgs.set(trimmed);
        try {
            if (trimmed) localStorage.setItem('desktop-vlc-args', trimmed);
            else localStorage.removeItem('desktop-vlc-args');
        } catch {
            /* not saved */
        }
        void this.checkVlcArgs();
    }
    async checkVlcArgs(): Promise<void> {
        if (!this.showDesktopPlayer) return;
        const typed = this.vlcArgs();
        if (!typed) {
            this.vlcArgsStatus.set('');
            return;
        }
        try {
            const response = await fetch(
                `${location.origin}/api/desktop-vlc?check=1&vlcArgs=${encodeURIComponent(typed)}`,
                { cache: 'no-store' }
            );
            const result = await response.json();
            const ignored: string[] = result.ignored ?? [];
            this.vlcArgsStatus.set(
                ignored.length
                    ? `Not allowed, so ignored: ${ignored.join(' ')}`
                    : `Using: ${(result.args ?? []).join(' ')}`
            );
        } catch {
            this.vlcArgsStatus.set('');
        }
    }
    setVlcPath(value: string): void {
        const trimmed = value.trim();
        this.vlcPath.set(trimmed);
        try {
            if (trimmed) localStorage.setItem('desktop-vlc-path', trimmed);
            else localStorage.removeItem('desktop-vlc-path');
        } catch {
            /* not saved */
        }
        void this.checkVlcPath();
    }
    /**
     * @param dropIfMissing on opening Settings: a saved location that no longer holds VLC (it was moved
     * or reinstalled elsewhere) is forgotten, so the VLC that is really there is used and shown.
     */
    async checkVlcPath(dropIfMissing = false): Promise<void> {
        if (!this.showDesktopPlayer) return;
        const typed = this.vlcPath();
        try {
            const response = await fetch(
                `${location.origin}/api/desktop-vlc?check=1` +
                    (typed ? `&vlcPath=${encodeURIComponent(typed)}` : ''),
                { cache: 'no-store' }
            );
            const result = await response.json();
            if (!result.installed && typed && dropIfMissing) {
                this.setVlcPath('');
                return;
            }
            if (result.installed) {
                this.vlcStatus.set(`VLC found: ${result.path}`);
            } else {
                this.vlcStatus.set(
                    typed
                        ? 'VLC was not found there. Type the folder VLC is installed in, or the full path to vlc.exe.'
                        : 'VLC was not found in the usual places. Install it, or type where it is installed.'
                );
            }
            (
                window as unknown as { __tvDesktopRecheckVlc?: () => void }
            ).__tvDesktopRecheckVlc?.();
        } catch {
            this.vlcStatus.set('');
        }
    }
    readonly players = input.required<SettingsPlayerOption[]>();
    readonly streamFormatEnum = input.required<typeof StreamFormat>();
    readonly isDesktop = input(false);
    /** Frame-copy embedded MPV engine is possible on this machine */
    readonly frameCopyAvailable = input(false);
    /** Frame-copy engine is what the current app run actually uses */
    readonly frameCopyActive = input(false);
    readonly supportsManagedExternalPlayers = input(false);
    readonly supportsExternalPlayerPathSettings = input(false);
    /**
     * Cross-playlist movie matching is Electron-only, so the auto-failover
     * toggle would control nothing in the PWA.
     */
    readonly supportsVodMultiSource = input(false);
    readonly selectRecordingFolder = output<void>();
    readonly externalAvailability = signal<{
        mpv: boolean | null;
        vlc: boolean | null;
    }>({
        mpv: null,
        vlc: null,
    });
    readonly checkingExternalPlayers = signal(false);
    readonly canCheckExternalPlayers = computed(
        () =>
            this.supportsExternalPlayerPathSettings() &&
            !!window.electron?.getExternalPlayerAvailability
    );
    private availabilityRequest = 0;

    constructor() {
        void this.checkVlcPath(true);
        void this.checkVlcArgs();
        markSectionForCheckOnFormEvents(this.form);
        effect((onCleanup) => {
            const form = this.form();
            if (!this.canCheckExternalPlayers()) return;
            void this.refreshExternalAvailability();
            let timer: ReturnType<typeof setTimeout>;
            const subscription = merge(
                form.controls.mpvPlayerPath.valueChanges,
                form.controls.vlcPlayerPath.valueChanges
            ).subscribe(() => {
                this.availabilityRequest++;
                this.externalAvailability.set({ mpv: null, vlc: null });
                this.checkingExternalPlayers.set(true);
                clearTimeout(timer);
                timer = setTimeout(
                    () => void this.refreshExternalAvailability(),
                    300
                );
            });
            onCleanup(() => {
                clearTimeout(timer);
                subscription.unsubscribe();
                this.availabilityRequest++;
            });
        });
    }

    async refreshExternalAvailability(): Promise<void> {
        const probe = window.electron?.getExternalPlayerAvailability;
        if (!this.canCheckExternalPlayers() || !probe) return;
        const request = ++this.availabilityRequest;
        this.checkingExternalPlayers.set(true);
        const value = this.form().getRawValue();
        try {
            const result = await probe({
                mpv: value.mpvPlayerPath ?? '',
                vlc: value.vlcPlayerPath ?? '',
            });
            if (request === this.availabilityRequest)
                this.externalAvailability.set(result);
        } catch {
            if (request === this.availabilityRequest)
                this.externalAvailability.set({ mpv: null, vlc: null });
        } finally {
            if (request === this.availabilityRequest)
                this.checkingExternalPlayers.set(false);
        }
    }

    externalPlayerStatusKey(): string {
        if (this.checkingExternalPlayers())
            return 'SETTINGS.EXTERNAL_PLAYER_CHECKING';
        const player: VideoPlayer = this.form().value.player;
        const available =
            player === VideoPlayer.MPV || player === VideoPlayer.VLC
                ? this.externalAvailability()[player]
                : null;
        if (available === true) return 'SETTINGS.EXTERNAL_PLAYER_FOUND';
        return available === false
            ? 'SETTINGS.EXTERNAL_PLAYER_INSTALL_HINT'
            : 'SETTINGS.EXTERNAL_PLAYER_UNKNOWN';
    }

    externalPlayerUnavailable(player: VideoPlayer): boolean {
        return (
            (player === VideoPlayer.MPV || player === VideoPlayer.VLC) &&
            this.externalAvailability()[player] === false
        );
    }

    isWebPlayerSelected(): boolean {
        return reportsPlaybackFailures(this.form().value.player);
    }

    /**
     * The fullscreen channel panel lives inside the fullscreen element the
     * shared controls own (the player view host). The legacy vendor chrome
     * fullscreens the engine's own element and external MPV/VLC own their
     * own window, so in both cases the toggle would control nothing.
     * Embedded MPV always renders the shared controls.
     */
    supportsFullscreenChannelPanel(): boolean {
        const value = this.form().value;
        return (
            (this.isWebPlayerSelected() &&
                value.webPlayerSharedControls !== false) ||
            value.player === VideoPlayer.EmbeddedMpv
        );
    }

    /**
     * The Up next card is part of the shared controls. Embedded MPV mounts
     * them only under the frame-copy engine; the native-view engine keeps
     * its own dock, where the toggle would control nothing.
     */
    supportsUpNextCard(): boolean {
        const value = this.form().value;
        return (
            (this.isWebPlayerSelected() &&
                value.webPlayerSharedControls !== false) ||
            (value.player === VideoPlayer.EmbeddedMpv && this.frameCopyActive())
        );
    }

    isExternalPlayerSelected(): boolean {
        const player = this.form().value.player;
        return player === VideoPlayer.MPV || player === VideoPlayer.VLC;
    }

    isEmbeddedMpvSelected(): boolean {
        return this.form().value.player === VideoPlayer.EmbeddedMpv;
    }
}
