/**
 * The Android app's side of the page.
 *
 * The same index.html runs in three places: GitHub Pages, a Claude Artifact,
 * and the Android app in android/. Only the app has `window.EvoNative`, a
 * Java object the app's WebView injects before the page runs (see
 * MainActivity.java). Everything here is a no-op without it, so the web builds
 * behave exactly as they did.
 *
 * Why the app needs its own storage at all: in a browser, a save lives in
 * localStorage, which is capped (5 MB on iOS Safari, counted as UTF-16) and
 * can be cleared by the browser on its own schedule. In the app it is a real
 * file in the app's private storage, limited only by free space on the phone,
 * and removed only when the app is uninstalled. That is the whole reason this
 * repo has an Android app.
 *
 * The bridge methods are synchronous (Android's @JavascriptInterface calls
 * block and return), which is what lets saveGame()/loadGame() keep their
 * synchronous signatures. The one asynchronous call is picking a file, which
 * has to wait for the system file picker; that comes back through
 * `window.__evoNative.fileResult`.
 */
export function nativeBridge() {
    return typeof window !== 'undefined' && window.EvoNative ? window.EvoNative : null;
}
export function isNativeApp() {
    return nativeBridge() !== null;
}
const pending = new Map();
let nextRequest = 1;
function hooks() {
    if (!window.__evoNative) {
        window.__evoNative = {
            fileResult(requestId, status, payload) {
                const resolve = pending.get(requestId);
                if (!resolve)
                    return;
                pending.delete(requestId);
                if (status === 'saved')
                    resolve({ status: 'saved' });
                else if (status === 'opened')
                    resolve({ status: 'opened', text: payload });
                else if (status === 'declined')
                    resolve({ status: 'declined' });
                else
                    resolve({ status: 'failed', message: payload || 'The file could not be used.' });
            },
        };
    }
    return window.__evoNative;
}
function request(start) {
    const bridge = nativeBridge();
    if (!bridge)
        return Promise.resolve({ status: 'failed', message: 'Not running in the Android app.' });
    hooks();
    const id = String(nextRequest++);
    return new Promise((resolve) => {
        pending.set(id, resolve);
        try {
            start(bridge, id);
        }
        catch (e) {
            pending.delete(id);
            resolve({ status: 'failed', message: e instanceof Error ? e.message : String(e) });
        }
    });
}
/** Lets the player choose where a file goes (Downloads, Drive, anywhere the
 * system picker offers) and writes it there. */
export function nativeSaveFile(filename, text) {
    return request((bridge, id) => bridge.saveFile(id, filename, text));
}
/** Lets the player pick a file and hands back its text. */
export function nativeOpenFile() {
    return request((bridge, id) => bridge.openFile(id));
}
/** Registers what the app should run when it goes to the background and
 * comes back. Pausing is the app's most reliable "about to be closed" signal:
 * Android can kill a background app without any page event firing. */
export function onAppLifecycle(onPause, onResume) {
    if (!isNativeApp())
        return;
    const h = hooks();
    h.onPause = onPause;
    h.onResume = onResume;
}
/** Whether this build of the app can update itself. */
export function canSelfUpdate() {
    const b = nativeBridge();
    return !!b && typeof b.checkForUpdate === 'function' && typeof b.installUpdate === 'function';
}
export function appVersion() {
    const b = nativeBridge();
    return b && typeof b.appVersion === 'function' ? b.appVersion() : null;
}
export function onUpdateState(listener) {
    if (!isNativeApp())
        return;
    hooks().onUpdate = listener;
}
export function checkForUpdate(manual) {
    nativeBridge()?.checkForUpdate?.(manual);
}
export function installUpdate() {
    nativeBridge()?.installUpdate?.();
}
