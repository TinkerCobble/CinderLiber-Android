# CinderLiber

**By CinderCat · Read freely. Ignite your curiosity.**

A private, independent e-reader and personal digital library supporting PDF and EPUB files.

CinderLiber stores DRM-free books and reading data on Android. When you connect Nextcloud, it sends reading changes directly to your server. The app has no vendor account, ads, analytics, billing, or hosted reader service. [cindercat.cc](https://cindercat.cc)

## Choose how to use the reader

- **Offline.** Use **Import** to add a local EPUB or PDF from Android Files. You can read, add marks and switch readers without a network connection.
- **Private server over a VPN.** Connect the VPN in Android, then use the trusted HTTPS address supplied by your Nextcloud administrator. Pair the device with the administrator's pairing file or sign in to Nextcloud in **Sync**. For a VPN-only server, reconnect the VPN before syncing or downloading a remote book. Read books you already imported or downloaded while offline.
- **Nextcloud over HTTPS.** For a server Android can reach directly, choose **Sync → Connect to an existing Nextcloud account** and enter its HTTPS address. Use browser approval or a Nextcloud app password. **Sync now** checks the connection. Book transfers are optional.
- **Shared book catalog.** Open **Catalog** and enter an accessible HTTPS OPDS catalog address. Select a title to download it to the device. Catalog access shares the books, while Nextcloud sync carries reading data. Private catalogs can use the same Android VPN route.

The same instructions are available in **About → How to use CinderLiber** and **Sync → Help with sync and VPN**.

## Read and sync

[Verified Android download and release notes](https://apps.cindercat.cc/cinderliber/)

Use Android 8 or later with Android System WebView 133 or later. The reader shows an update prompt when the installed WebView is too old.

1. Tap **Import** and select a file from Android Files. Files shared from another Android app can also be opened with CinderLiber when the file type is recognized.
2. Tap the page once to show the controls. Open **Aa** to choose continuous scrolling, colors, a typeface, text size and layout. Choose **Pure black** for a `#000000` page. You can import a font from Android Files. Open a PDF in its original layout or choose **Reflow text** for adjustable typography in PDFs with selectable text.
3. Connect each Android device to the same Nextcloud account. Use a pairing file if your administrator supplies one. Once paired, import the same book file on both devices. You can also enable **Also upload book files** on the device that has the book, then download it from the other device's shelf.
4. To test the connection, add a bookmark to a sample book, tap **Sync now**, and check **Marks** on the other device. The reader checks at startup and on **Sync now**. Changes made offline wait until the next sync. Sync settings control new downloads, paired drive copies and reading data. Drive copies go through Nextcloud. The desktop confirms verified copies at a subsequent sync. Device-only reading keeps new reading changes local and leaves any earlier shared copies intact.

Tap the page, then **Scroll** and **Start** to move through a book hands-free. Change speed with the slider or the **−** and **+** buttons while the book moves. **Pause** keeps your place, and **×** stops and closes the controls. Each reader's speed is remembered on that device. Tap **Listen** to read the visible passage or selected text with an installed offline Android voice.

Nextcloud uses the established **CinderCat Reader** folder so earlier installations and CinderLiber can read the same sync data. Position, bookmarks, highlights, notes, notebook entries, and book details participate in sync. File uploads are opt-in. The reading-data export covers library records, marks, and reading positions. Keep copies of the books themselves with your normal file backup.

### Share a library with another reader

On the Library screen, tap **Switch reader**, enter a name, and tap **Add reader**. Each reader keeps a separate reading position, bookmarks, highlights, notes, favorites, and finished books. Imported books remain on the shared shelf. **My reading** retains the library's original reading history. CinderLiber remembers your last selection on each device.

On another device paired to the same Nextcloud account, use **Sync now** and then choose the same reader from **Switch reader**. Readers are available offline once loaded. Anyone using that shared connection can select any of its readers. For separate access permissions, use separate Nextcloud accounts. **Export reading data** backs up the selected reader and the shared book records. Restore it while that reader is selected.

## Define a word offline

Long-press a word and choose **Define** in Android’s text menu or the reader’s selection controls. The bundled English dictionary uses Open English Wordnet 2026. [Dictionary license](app/src/main/assets/wordnet-LICENSE.md)

## Build

Use Android SDK Platform 36, JDK 17 or later, Git, Node.js, npm, PowerShell 7, and Python 3.11 or newer. **Prepare-Assets** fetches pinned Foliate code and locked browser dependencies. **Prepare-WordNet** checks the pinned dictionary archive before generating the bundled database. Run it again after `gradle clean`.

On Windows:

```powershell
pwsh -NoProfile -File scripts/Prepare-Assets.ps1
python scripts/Prepare-WordNet.py
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
```

On Linux or macOS with the same tools:

```sh
pwsh -NoProfile -File scripts/Prepare-Assets.ps1
python3 scripts/Prepare-WordNet.py
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
```

Use a disposable emulator for the debug APK and instrumented tests. The debug APK has its own signing key. Use the published installer for updates to an existing signed installation.

## License

CinderLiber's original code, documentation, and artwork are released under the [MIT License](LICENSE). Third-party components retain their own licenses. The asset preparation step includes the upstream notices with the bundled libraries.

## App updates

Tap the CinderLiber logo → App updates. Enable automatic updates when prompted or use the App updates dialog. With this option on, direct APK installs check the signed CinderCat Apps feed when you open the app, at most once every six hours after a successful check. Android 12 and later can install verified releases while the app is closed and the device is idle on an unmetered connection. Allow installs from this app once if Android asks. Android 8–11 requires approval for each update. Use Check now for an immediate check or turn off automatic checks. Store installations use the store's updates. Checks send no library content or identifiers.
