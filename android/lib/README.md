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
    hachidori.backend = LocalBackend(context, File(getExternalFilesDir(null), "yomitan"))   // or RemoteBackend(context, authority)
    hachidori.enabled = true                                   // persisted
    hachidori.extensions.installFromUrl(url, sha256)           // off the main thread; or installFromAsset(name, sha256)
    hachidori.attach(activity, overlayParent)                  // hidden background page + popup overlay
    hachidori.showPopup(sentence, offset, rectOnScreen, dark)
    hachidori.hidePopup(); hachidori.isShowing
    hachidori.onTapOutside = { x, y -> ... }                   // a tap on the overlay outside the popup, screen px
    hachidori.onPopupShown / onPopupHidden
    hachidori.openSettings(activity)                           // SettingsActivity, in this library
    hachidori.detach()                                         // in onDestroy; hachidori.flush() in onPause

`attach` returns false when Hachidori is off, no backend is set or no extension is installed. Set the backend
before the first `attach` or `openSettings`; it is kept for the life of the process.

## Dictionaries: DictionaryBackend

- `LocalBackend(context, dir)`: the owner of the store (kumapie). `dir` holds `dictionaries.json` and the
  dictionary folders. Needs `libhachidori_native.so` (below).
- `RemoteBackend(context, authority)`: every call goes to the owning app through a ContentProvider. Needs no
  native library. Archives travel as ParcelFileDescriptors, never inside Bundles.
- Owner side: declare a provider that extends `HachidoriStoreProvider` (override `createBackend` to change the
  directory) and protect it with a signature permission both apps share:

      <permission android:name="your.app.permission.HACHIDORI_STORE" android:protectionLevel="signature" />
      <provider android:name=".YourStore" android:authorities="your.app.hstore" android:exported="true"
          android:permission="your.app.permission.HACHIDORI_STORE" />

  A client app declares `<uses-permission>` for it and is signed with the same key. Measured on the emulator:
  about +1 ms per lookup through the provider.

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
caches in mind. The settings activity stays alive while a request or port is open: Back then sends the task to
the background instead of finishing.

## Extension zip

`python scripts/build-android.py --output-dir <dir> --zip <out>` writes `hachidori-android-<version>.zip` and
`.sha256`. `ExtensionInstaller` checks the sha256, unpacks into `files/hachidori-ext/<version>/` and drops older
versions. A new version is picked up when the process restarts.
