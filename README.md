# Versowren

A book reader for Android 8 and newer and for macOS 15 and newer. No ads or accounts, and the app has no analytics of its own.

**Formats:** EPUB, MOBI, AZW3, FB2, PDF, DjVu, DOC, DOCX, ODT, RTF, CHM, CBZ, CBR, TXT, Markdown, HTML. DRM-protected books are not supported.

**Reading:** pages or scroll, themes, highlights and notes, search, a built-in offline English dictionary, optional on-device translation, and read aloud with a sleep timer.

On the Mac, words you look up are kept in a list and underlined wherever they appear in your books. DjVu pages and comics are not underlined. The list is not synced.

**Library:** collections, favourites, ratings, quotes. Android also has a device scan, reading activity, OPDS catalogs, custom fonts, backup, folder sync and a home-screen widget.

The Mac app copies each book you add into `~/Library/Application Support/Leafmark/books`, so you can move or delete the original. Removing a book from the library puts that copy in the Trash.

**Sync:** reading position, highlights, notes, collections, favourites, ratings and reviews move between devices through a small server that you run yourself. They are encrypted on the device first. Book files and reading time are not synced. See [sync/README.md](sync/README.md).

## Privacy

- Books, notes and reading history stay on your device unless you turn on sync.
- The network is used only for online catalogs you open, and for sync and translation if you turn them on.
- Translation on Android uses Google ML Kit, which is proprietary. It starts only after you choose a language. Text is translated on the device, but ML Kit downloads language files from Google and [sends Google technical usage data](https://developers.google.com/ml-kit/terms), not what you read.
- On Android the app can ask for access to all files, to find books in any folder. You can refuse and open books one at a time.

## Layout

- `engine/`: Rust library used by both apps. It parses books, looks up words and merges synced data.
- `app/`: Android app in Kotlin and Compose. `assets/reader.js` lays out pages in both apps.
- `mac/`: Mac app in SwiftUI.
- `sync/`: Cloudflare Worker with a D1 database.
- `tools/`: makes the dictionary file and the Mac icon.

Some internal names, such as the app ID and the engine library, still say `leafmark`. That was the working name, and changing them would break existing installs. This project has no connection to other apps called Leafmark.

## Build

Android needs JDK 21, Android SDK platform 37.2, NDK 28.2, Rust with the Android targets, and `cargo-ndk`:

    ./build.sh debug

Release builds are signed when a `keystore.properties` file is present. Never commit it or the keystore.

The Mac app needs Rust and Apple's Command Line Tools with a macOS 15 or 26 SDK, or Xcode:

    mac/build.sh

Tests:

    (cd engine && cargo test && cargo build)
    (cd sync && npm install && npm test)

The sync tests use the engine's command-line tool, so build the engine first.

## Licence

MIT, without any warranty. Dependencies and data keep their own licences; see [NOTICES.md](NOTICES.md).
