# hachidori-android

Hachidori's popup, settings page and link to a computer inside an Android app. Native apps draw their own text
and ask this library to draw the popup over a word. The library holds no extension files: the app installs a
build of the fork (`scripts/build-android.py --zip <dir>`) at run time.

Package `io.github.pedrubik2000.hachidori`, Gradle module `:hachidori-android`, minSdk 26.

## Add it

Add the fork as a git submodule (kumapie-tv already does this for KumaHub), then in `settings.gradle.kts`:

    include(":hachidori-android")
    project(":hachidori-android").projectDir = file("hachidori/android/lib")

and in the app: `implementation(project(":hachidori-android"))`. The module uses the AGP built-in Kotlin of the
host build and needs `com.squareup.okhttp3:okhttp` and `androidx.webkit:webkit`, which it declares itself.

## Use it

    val hachidori = Hachidori.get(context)
    hachidori.backend = LocalBackend.get(context, File(getExternalFilesDir(null), "yomitan"))   // or RemoteBackend(context, authority)
    hachidori.enabled = true                                   // persisted
    hachidori.extensions.installFromUrl(url, sha256)           // off the main thread; or installFromAsset(name, sha256)
    hachidori.attach(activity, overlayParent)                  // call in onResume
    hachidori.showPopup(sentence, offset, rectOnScreen, dark)  // true = shown or queued; false: no overlay or offset outside sentence
    hachidori.hidePopup(); hachidori.isShowing
    hachidori.onTapOutside = { x, y -> ... }                   // a tap on the overlay outside the popup, screen px
    hachidori.onPopupShown / onPopupHidden
    hachidori.appAnki = { request -> reply }                   // AnkiConnect request JSON in, {result, error} out
    hachidori.ankiTarget = AnkiTarget.APP                      // or ANKICONNECT (default); persisted per device
    hachidori.scenePicture = { jpegBytesOrNull }               // what the user sees now: {screenshot}
    hachidori.sceneAudio = { mp3OrOggOpusBytesOrNull }         // the line being watched: {sentence-audio}
    hachidori.presetAnki(deck, model, mapOf("Word" to "{expression}"))  // replaces the Anki templates; see Mining
    hachidori.openSettings(activity)                           // SettingsActivity, in this library
    hachidori.detach(activity)                                 // in onDestroy; hachidori.flush() in onPause

`attach` returns false when Hachidori is off, no backend is set or no extension is installed. A `showPopup` before the
overlay page has loaded is kept (the last one only) and shown when it is ready; the overlay stays hidden meanwhile. Set the backend
before the first `attach` or `openSettings`; it is kept for the life of the process.

Lifecycle: there is one hidden background page (and one engine) per process, created by the first `attach` and
kept. Only the popup overlay belongs to an activity. `attach` records the calling activity as the owner and
replaces the overlay if another activity owned it; `detach(activity)` does nothing unless that activity is the
owner. So several activities can call `attach` in `onResume` and `detach(this)` in `onDestroy`, and switching
between them does not reload the engine. `release()` also destroys the background page.

## Mining

With no computer linked, the extension sends AnkiConnect requests to 127.0.0.1:8765. With `ankiTarget = APP` and
`appAnki` set, the library answers them with `appAnki` on one worker thread instead (the app's own card store);
otherwise they go to an AnkiConnect app on the device. With Hachidori's Sharing link on, mining goes to the computer
before any of this. `presetAnki` writes the Default template (deck, note type, field markers such as `{expression}`,
`{reading}`, `{furigana-plain}`, `{cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}`, `{sentence-furigana-plain}`,
`{main-definition}`, `{glossary}`, `{audio}`, `{frequencies}`, `{pitch-accent-positions}`, `{document-title}`), so
mine works without opening Settings. Capture screenshot is turned on when a field maps `{screenshot}`. It replaces every template and keeps the AnkiConnect address and key: call it
when the user picks a target, not at every start. It returns false when no backend is set, no extension is
installed, or the options use profiles (the experimental Profiles or Multiple languages switch). The hook answers
only POSTs to port 8765, `guiBrowse` (the popup's View button) included: the app opens its own card. Without the hook, a `guiBrowse` is not sent to the AnkiConnect app, whose
background service Android stops from opening screens: the library opens `anki://x-callback-url/browser` itself, in
kuma3 when it is installed, else in whichever app handles the link. While Hachidori is linked to a computer, the
device's own `dictionaries.json` is never written: the computer's list is kept only in storage.

The note's picture and line audio come from the app. `scenePicture` returns a JPEG of what the user sees (the video
frame, the manga page) and stands in for the browser's tab capture, so `{screenshot}` follows the template's
"Capture screenshot" switch as on a computer (AVIF screenshots included). `sceneAudio` returns the current line as MP3
or Ogg Opus (other formats are refused); while it is set, every popup note fills `{sentence-audio}` with it, as a
YouTube caption does on a computer. Both are called on the WebView's JavaBridge thread, never the main thread, only
when a note is added; return null when there is nothing, and the note goes in with a warning. They work with either
`ankiTarget`. `{gif}` is not recorded and falls back to the screenshot.

## Dictionaries: DictionaryBackend

- `LocalBackend.get(context, dir)`: the owner of the store (kumapie), one instance per process. `dir` holds
  `dictionaries.json` and the dictionary folders (the first call decides `dir`). Needs `libhachidori_native.so`
  (below). `HachidoriStoreProvider` uses the same instance, so the owner's own popup and every remote client share
  one engine, one dictionary list and one stage folder. The engine has one load set: every client sees the same
  dictionaries in the same order.
- The owner app may edit `dictionaries.json` itself: do the whole read-change-write inside
  `synchronized(DictionaryListLock) { }`, the lock the library holds for every read and write of that file. Keep it short (file work only): the
  engine's file reads wait on it, so never wait on the main thread or the engine inside it.
- `RemoteBackend(context, authority)`: every call goes to the owning app through a ContentProvider. Needs no
  native library. Archives travel as ParcelFileDescriptors, never inside Bundles.
- `HubBackend(post, cacheDir)`: the store of a computer, through the owner app's KumaHub link. `post(path, body)`
  sends a signed POST to the PC hub (`/hd/call`, `/hd/stream`) and returns the open connection; check the hub's
  `X-Sig` there and allow a 600 s read timeout (imports and index builds on the computer are long). The PC runs `android/pc` (`PcStore(dir, dll).serve()`, loopback port 8772, or HACHIDORI_PORT) and the hub
  `relayHachidori()`. Reads only for files: imports and archive writes happen on the computer. One engine on the
  computer for every linked device: they share its dictionaries and order.
- Owner side: declare an exported provider that extends `HachidoriStoreProvider` (override `createBackend` to
  change the directory). The provider lets in callers signed with the owner's own key, and callers whose signing
  certificate SHA-256 is in `allowedCertificates` (override it; Android 9 or later). Apps signed with different
  keys can share the store this way:

      <provider android:name=".YourStore" android:authorities="your.app.hstore" android:exported="true" />

      class YourStore : HachidoriStoreProvider() {
          override val allowedCertificates = setOf("<client cert sha-256, 64 hex digits>")
      }

  Calls time out after 60 s (imports, dictionary loads and file moves after 10 minutes). Measured on the emulator:
  about +1 ms per lookup through the provider.
- Another app's own dictionaries (Android, LocalBackend or RemoteBackend): `OwnedDictionaries.import(backend, zip,
  owner, key)` installs a zip into the owner's store, replacing that owner+key; `remove(backend, owner, key)`,
  `keys(backend, owner)` (also prunes entries whose folder is gone). Entries carry `owner` and `key` in
  `dictionaries.json`: Hachidori shows them, a synced dictionary state never drops them (only their enabled flag
  follows it), and an import whose title belongs to any other dictionary fails without touching it. The owner app
  must keep both fields when it rewrites the list and leave owned entries out of what it syncs to other devices.
- Dictionary images: `call(MEDIA_BYTES, ["<dictionary title>", "<path>"])` returns the file's bytes as an
  ISO-8859-1 string ("" when missing) in one call under the engine lock, on every backend. Don't pair
  `hdw_media` with `hdw_media_data`: the engine keeps one media buffer for every caller, so another app's lookup
  can land between them. On the PC, `POST /hd/media {"dictionary","path"}` returns the raw bytes (404 when missing).

## What the host app must add

- `libhachidori_native.so` for the apps that own a store (LocalBackend): `jniLibs/arm64-v8a`,
  `armeabi-v7a`, `x86_64`, from `C:\dojo\work\hachidori-native\out\<abi>\`. Set
  `packaging { jniLibs { useLegacyPackaging = true } }` if the host does not already.
- Cleartext `ws://` for the link to a computer: the library does not change the host's network security config.
  The relay speaks `ws://` only, so the host needs `android:networkSecurityConfig` with
  `<base-config cleartextTrafficPermitted="true" />` (OkHttp refuses cleartext otherwise). The library only opens
  sockets to loopback, 10/8, 172.16/12, 192.168/16, 100.64/10 and `*.ts.net` hosts, with no redirects.
- `INTERNET` comes with the library manifest. `SettingsActivity` is declared there too.
- Tell the user a few things yourself: the first install of the extension needs a network or a bundled zip.

## Memory

The popup page keeps garbage after lookups. After each popup hide and each settings close the library asks the
process to trim memory (`TRIM_MEMORY_RUNNING_LOW`), at most once per 60 s. The trim is app-wide, so keep your own
caches in mind. `SettingsActivity` has its own task affinity (`<applicationId>.hachidori`). While a request or port is open, Back
sends only that task to the background; the host app stays in front.

## Extension zip

`python scripts/build-android.py --output-dir <dir> --zip <out>` writes `hachidori-android-<version>.zip` and
`.sha256`. `ExtensionInstaller` checks the sha256 and unpacks into `files/hachidori-ext/<version>-<sha8>/`. It
never deletes the folder a running Hachidori serves from; older folders are deleted at the next process start,
and a new build is picked up then. `installFromUrl` follows redirects (GitHub release assets redirect) and
requires https on every hop.
