import type { EpgGuideChannel, EpgGuideSource } from './epg-guide-source';
import { decideEpgGuideSelect } from './epg-guide-tv-preview';

/** Coordinates preview clicks and commits from the keyboard or a double-click. */
export function createEpgGuideRowActivation(
    source: EpgGuideSource,
    rows: () => readonly EpgGuideChannel[],
    notify: (id: string) => void,
    close: () => void
) {
    let pointerTune:
        | {
              channel: EpgGuideChannel;
              started: boolean;
              confirmed: boolean;
              committed: boolean;
          }
        | undefined;
    const activate = (
        channel: EpgGuideChannel | undefined,
        confirmed?: () => void,
        skipActive = !confirmed
    ): boolean => {
        if (!channel) return false;
        if (
            skipActive &&
            channel.id === source.activeChannelId() &&
            (source.livePlayback?.() ?? true) &&
            !source.canRetuneActive?.() &&
            source.channels().find((row) => row.id === channel.id)?.epgKey ===
                channel.epgKey
        )
            return false;
        if (confirmed)
            source.activate(channel.id, channel.epgKey, rows(), confirmed);
        else source.activate(channel.id, channel.epgKey, rows());
        notify(channel.id);
        return true;
    };

    const commit = (
        channel: EpgGuideChannel | undefined,
        allowRetry: boolean
    ): void => {
        pointerTune = undefined;
        if (!channel) return;
        // TV app: first select shows the channel in the corner, the second goes full screen.
        const select = decideEpgGuideSelect(channel.id);
        if (select === 'preview') {
            activate(channel, undefined, false);
            return;
        }
        if (select === 'commit') return; // the shell opens the full-screen player itself
        const confirmed = source.closeOnPlaybackConfirmation
            ? close
            : undefined;
        const retry =
            allowRetry &&
            (confirmed
                ? source.retryActive?.(channel, rows(), confirmed)
                : source.retryActive?.(channel, rows()));
        if (retry) notify(channel.id);
        else if (!activate(channel, confirmed)) return close();
        if (!confirmed) close();
    };

    return {
        activate(
            channel: EpgGuideChannel | undefined,
            watchLive = false
        ): void {
            pointerTune = undefined;
            activate(
                channel,
                undefined,
                !watchLive || !source.canRetuneActive?.(true)
            );
        },
        commit,
        pointer(channel: EpgGuideChannel, allowRetry?: boolean): void {
            if (allowRetry !== undefined) {
                const tune = pointerTune;
                if (
                    !tune?.started ||
                    tune.channel.id !== channel.id ||
                    tune.channel.epgKey !== channel.epgKey
                )
                    return commit(channel, allowRetry);
                tune.committed = true;
                if (tune.confirmed) close();
                return;
            }
            // TV and Windows app: a click on the channel name is a select too. The first one
            // shows the corner picture, the next one on the same channel goes full screen.
            const select = decideEpgGuideSelect(channel.id);
            if (select === 'preview') {
                pointerTune = undefined;
                activate(channel, undefined, false);
                return;
            }
            if (select === 'commit') return; // the shell opens the full-screen player itself
            if (!source.closeOnPlaybackConfirmation) {
                activate(channel);
                return;
            }
            const tune = {
                channel,
                started: false,
                confirmed: false,
                committed: false,
            };
            pointerTune = tune;
            tune.started = activate(
                channel,
                () => {
                    tune.confirmed = true;
                    if (pointerTune === tune && tune.committed) close();
                },
                true
            );
        },
    };
}
