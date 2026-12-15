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

/** The Java object, as MainActivity.Bridge defines it. */
interface EvoNativeBridge {
  /** The saved run, or null if there is none. */
  readSave(): string | null;
  /** '' on success, otherwise 'nospace:<message>' or 'error:<message>'. */
  writeSave(json: string): string;
  clearSave(): void;
  /** Opens the system "save as" picker; answers via fileResult. */
  saveFile(requestId: string, filename: string, text: string): void;
  /** Opens the system "open" picker; answers via fileResult. */
  openFile(requestId: string): void;
  /** This build's name, e.g. "1.0.7". Absent in builds before updates. */
  appVersion?(): string;
  /** Asks GitHub for a newer build; answers via onUpdate. `manual` makes it
   * report "none" and errors too, not just an available update. */
  checkForUpdate?(manual: boolean): void;
  /** Downloads the newer build and opens Android's installer; progress and
   * failures come back via onUpdate. */
  installUpdate?(): void;
}

/** Hooks the app calls into. Defined here, on window, so the Java side only
 * ever calls names this file owns. */
interface EvoNativeHooks {
  onPause?: () => void;
  onResume?: () => void;
  fileResult: (requestId: string, status: string, payload: string) => void;
  onUpdate?: (state: UpdateState, detail: string) => void;
}

/** What the app reports about updates.
 * - available: a newer build exists; detail is its version name.
 * - none: this is the newest (only reported for a manual check).
 * - downloading: detail is a percentage, or '' if the size is unknown.
 * - installing: the installer is open.
 * - permission: the player was sent to allow installs from Evo.
 * - error: detail says what went wrong. */
export type UpdateState = 'available' | 'none' | 'downloading' | 'installing' | 'permission' | 'error';

declare global {
  interface Window {
    EvoNative?: EvoNativeBridge;
    __evoNative?: EvoNativeHooks;
  }
}

export function nativeBridge(): EvoNativeBridge | null {
  return typeof window !== 'undefined' && window.EvoNative ? window.EvoNative : null;
}

export function isNativeApp(): boolean {
  return nativeBridge() !== null;
}

export type NativeFileOutcome =
  | { status: 'saved' }
  | { status: 'opened'; text: string }
  | { status: 'declined' }
  | { status: 'failed'; message: string };

const pending = new Map<string, (outcome: NativeFileOutcome) => void>();
let nextRequest = 1;

function hooks(): EvoNativeHooks {
  if (!window.__evoNative) {
    window.__evoNative = {
      fileResult(requestId, status, payload) {
        const resolve = pending.get(requestId);
        if (!resolve) return;
        pending.delete(requestId);
        if (status === 'saved') resolve({ status: 'saved' });
        else if (status === 'opened') resolve({ status: 'opened', text: payload });
        else if (status === 'declined') resolve({ status: 'declined' });
        else resolve({ status: 'failed', message: payload || 'The file could not be used.' });
      },
    };
  }
  return window.__evoNative;
}

function request(start: (bridge: EvoNativeBridge, id: string) => void): Promise<NativeFileOutcome> {
  const bridge = nativeBridge();
  if (!bridge) return Promise.resolve({ status: 'failed', message: 'Not running in the Android app.' });
  hooks();
  const id = String(nextRequest++);
  return new Promise((resolve) => {
    pending.set(id, resolve);
    try {
      start(bridge, id);
    } catch (e) {
      pending.delete(id);
      resolve({ status: 'failed', message: e instanceof Error ? e.message : String(e) });
    }
  });
}

/** Lets the player choose where a file goes (Downloads, Drive, anywhere the
 * system picker offers) and writes it there. */
export function nativeSaveFile(filename: string, text: string): Promise<NativeFileOutcome> {
  return request((bridge, id) => bridge.saveFile(id, filename, text));
}

/** Lets the player pick a file and hands back its text. */
export function nativeOpenFile(): Promise<NativeFileOutcome> {
  return request((bridge, id) => bridge.openFile(id));
}

/** Registers what the app should run when it goes to the background and
 * comes back. Pausing is the app's most reliable "about to be closed" signal:
 * Android can kill a background app without any page event firing. */
export function onAppLifecycle(onPause: () => void, onResume: () => void): void {
  if (!isNativeApp()) return;
  const h = hooks();
  h.onPause = onPause;
  h.onResume = onResume;
}

/** Whether this build of the app can update itself. */
export function canSelfUpdate(): boolean {
  const b = nativeBridge();
  return !!b && typeof b.checkForUpdate === 'function' && typeof b.installUpdate === 'function';
}

export function appVersion(): string | null {
  const b = nativeBridge();
  return b && typeof b.appVersion === 'function' ? b.appVersion() : null;
}

export function onUpdateState(listener: (state: UpdateState, detail: string) => void): void {
  if (!isNativeApp()) return;
  hooks().onUpdate = listener;
}

export function checkForUpdate(manual: boolean): void {
  nativeBridge()?.checkForUpdate?.(manual);
}

export function installUpdate(): void {
  nativeBridge()?.installUpdate?.();
}
