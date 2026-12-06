import type { EpgGuideChannel, EpgGuideSource } from './epg-guide-source';
import { createEpgGuideRowActivation } from './epg-guide-row-activation';
import { EPG_GUIDE_PREVIEW_ENDED_EVENT } from './epg-guide-tv-preview';

describe('single click on a channel name in the TV / Windows app', () => {
    let showing = false;
    const channel = { id: '7', epgKey: 'k' } as EpgGuideChannel;
    let activate: jest.Mock;
    let close: jest.Mock;
    let row: ReturnType<typeof createEpgGuideRowActivation>;

    beforeEach(() => {
        showing = false;
        document.documentElement.classList.add('tv-shell');
        (window as unknown as { __tvShell: object }).__tvShell = {
            previewCapable: () => true,
            previewShowing: () => showing,
        };
        document.dispatchEvent(new CustomEvent(EPG_GUIDE_PREVIEW_ENDED_EVENT));
        activate = jest.fn();
        close = jest.fn();
        const source = {
            activeChannelId: () => undefined,
            channels: () => [channel],
            closeOnPlaybackConfirmation: true,
            activate,
        } as unknown as EpgGuideSource;
        row = createEpgGuideRowActivation(source, () => [channel], jest.fn(), close);
    });
    afterEach(() => {
        document.documentElement.classList.remove('tv-shell');
        delete (window as unknown as { __tvShell?: object }).__tvShell;
    });

    it('shows the corner picture first and does not close the guide', () => {
        row.pointer(channel);
        expect(activate).toHaveBeenCalledTimes(1);
        expect(activate.mock.calls[0]).toHaveLength(3); // no "confirmed" callback: stays in the guide
        expect(close).not.toHaveBeenCalled();
    });

    it('a second click on the same channel leaves it to the shell (full screen)', () => {
        row.pointer(channel);
        showing = true;
        row.pointer(channel);
        expect(activate).toHaveBeenCalledTimes(1);
    });
});
