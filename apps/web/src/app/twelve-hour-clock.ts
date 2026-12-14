import { DatePipe } from '@angular/common';

/**
 * Windows app only: times in the guide and lists read 1:30 PM instead of 13:30.
 *
 * The Windows shell script (tv.js) sets `window.__tvShell12h` before the app starts; in every other
 * build (browser, Fire TV, phone) nothing is set and this does nothing. The guide templates ask the
 * date pipe for the fixed format 'HH:mm' (24 hour), so that one format is swapped for 'h:mm a'.
 */
export function installTwelveHourClock(): void {
    if (typeof window === 'undefined') return;
    if (!(window as unknown as { __tvShell12h?: boolean }).__tvShell12h) return;
    const proto = DatePipe.prototype as unknown as {
        transform: (...args: unknown[]) => unknown;
    };
    const original = proto.transform;
    proto.transform = function (this: unknown, ...args: unknown[]) {
        const format = args[1];
        if (typeof format === 'string' && format.includes('HH:mm')) {
            args[1] = format.replace(/HH:mm/g, 'h:mm a');
        }
        return original.apply(this, args);
    };
}
