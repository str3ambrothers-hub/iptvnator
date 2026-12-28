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
import { SettingsNetworkTvSectionComponent } from './settings-network-tv-section.component';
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
        SettingsNetworkTvSectionComponent,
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

    /** Fire TV app only: who decodes Dolby and DTS sound (kill switch: localStorage['movie-sound-setting']='off'). */
    readonly showMovieSound = (() => {
        try {
            return (
                document.documentElement.classList.contains('tv-movie-sound') &&
                localStorage.getItem('movie-sound-setting') !== 'off'
            );
        } catch {
            return false;
        }
    })();
    readonly movieSound = signal<string>(
        (() => {
            try {
                return localStorage.getItem('movie-sound') || 'auto';
            } catch {
                return 'auto';
            }
        })()
    );
    setMovieSound(value: string): void {
        this.movieSound.set(value);
        try {
            localStorage.setItem('movie-sound', value);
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
    /**
     * How VLC opens Movies and Series (Windows app). The choices become the option list the app sends to
     * VLC; the app only passes on options from a built-in safe list. The same defaults are used by the
     * player until something is changed here.
     */
    readonly vlcOptions = signal<VlcOptions>(readVlcOptions());
    readonly vlcLanguages = VLC_LANGUAGES;
    setVlcOption<K extends keyof VlcOptions>(key: K, value: VlcOptions[K]): void {
        const next = { ...this.vlcOptions(), [key]: value };
        this.vlcOptions.set(next);
        try {
            localStorage.setItem('desktop-vlc-args', vlcOptionsToArgs(next));
        } catch {
            /* not saved */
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

/** The options a person can pick for VLC. */
export interface VlcOptions {
    fullscreen: boolean;
    subtitles: string; // 'off' | 'auto' | a language code
    audio: string; // 'default' | a language code
    onTop: boolean;
    hideTitle: boolean;
    hideOsd: boolean;
    deinterlace: boolean;
    softwareDecoding: boolean;
    closeWhenDone: boolean;
}

export const VLC_DEFAULT_OPTIONS: VlcOptions = {
    fullscreen: true,
    subtitles: 'off',
    audio: 'eng',
    onTop: true,
    hideTitle: false,
    hideOsd: false,
    deinterlace: false,
    softwareDecoding: false,
    closeWhenDone: true,
};

/** What VLC opened with before English audio and closing when done became the defaults. */
export const VLC_OLD_DEFAULT_ARGS = '--fullscreen --no-spu --video-on-top';

/** VLC matches track languages by their 2 or 3 letter codes, and streams use either: send both. */
const VLC_LANGUAGE_CODES: Record<string, string> = {
    eng: 'eng,en',
    fra: 'fra,fre,fr',
    spa: 'spa,es',
    deu: 'deu,ger,de',
    ita: 'ita,it',
    por: 'por,pt',
    ara: 'ara,ar',
    hin: 'hin,hi',
};

export const VLC_LANGUAGES: { code: string; label: string }[] = [
    { code: 'eng', label: 'English' },
    { code: 'fra', label: 'French' },
    { code: 'spa', label: 'Spanish' },
    { code: 'deu', label: 'German' },
    { code: 'ita', label: 'Italian' },
    { code: 'por', label: 'Portuguese' },
    { code: 'ara', label: 'Arabic' },
    { code: 'hin', label: 'Hindi' },
];

export function vlcOptionsToArgs(o: VlcOptions): string {
    const args: string[] = [];
    if (o.fullscreen) args.push('--fullscreen');
    if (o.subtitles === 'off') args.push('--no-spu');
    else if (o.subtitles !== 'auto') args.push(`--sub-language=${o.subtitles}`);
    if (o.audio !== 'default')
        args.push(
            `--audio-language=${VLC_LANGUAGE_CODES[o.audio] ?? o.audio}`
        );
    if (o.onTop) args.push('--video-on-top');
    if (o.hideTitle) args.push('--no-video-title-show');
    if (o.hideOsd) args.push('--no-osd');
    if (o.deinterlace) args.push('--deinterlace=1');
    if (o.softwareDecoding) args.push('--avcodec-hw=none');
    if (o.closeWhenDone) args.push('--play-and-exit');
    return args.join(' ');
}

export function vlcArgsToOptions(text: string): VlcOptions {
    const tokens = text.split(/\s+/).filter(Boolean);
    const has = (t: string) => tokens.includes(t);
    const value = (name: string) => {
        const hit = tokens.find((t) => t.startsWith(`${name}=`));
        return hit ? hit.slice(name.length + 1) : '';
    };
    return {
        fullscreen: has('--fullscreen'),
        subtitles: has('--no-spu') ? 'off' : value('--sub-language') || 'auto',
        audio: value('--audio-language').split(',')[0] || 'default',
        onTop: has('--video-on-top'),
        hideTitle: has('--no-video-title-show'),
        hideOsd: has('--no-osd'),
        deinterlace: has('--deinterlace=1'),
        softwareDecoding: has('--avcodec-hw=none'),
        closeWhenDone: has('--play-and-exit'),
    };
}

function readVlcOptions(): VlcOptions {
    try {
        const saved = localStorage.getItem('desktop-vlc-args');
        if (saved === null) return { ...VLC_DEFAULT_OPTIONS };
        if (saved.trim() === VLC_OLD_DEFAULT_ARGS) {
            // Never changed by hand: move to the new defaults.
            localStorage.setItem(
                'desktop-vlc-args',
                vlcOptionsToArgs(VLC_DEFAULT_OPTIONS)
            );
            return { ...VLC_DEFAULT_OPTIONS };
        }
        return vlcArgsToOptions(saved);
    } catch {
        return { ...VLC_DEFAULT_OPTIONS };
    }
}
