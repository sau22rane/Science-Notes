# Notes for AI coding agents

You are probably here because someone wants their own copy of Science Notes: a handwriting notes app for an
S Pen tablet, a companion Mac app, and the tools that train its on-device handwriting model. This file
says how the pieces fit, how to make it theirs, and the rules that keep their notes safe. The person's
own words come first; where they say nothing, follow this.

Nearly all of this code was written by Claude in Claude Code, working with its owner. It is a personal
tool, not a library, so expect to change it rather than configure it.

## What's here

| Folder | What it is | Language |
|---|---|---|
| `android-app/` | The tablet app (package `com.notedrop.app`, minSdk 26, targetSdk 35) | Kotlin, Jetpack Compose, custom `View` for the canvas |
| `mac-app/` | Science Notes for Mac: reads a vault PDF while its notes open on the tablet | Swift (AppKit, PDFKit), built with `swiftc`, no Xcode project |
| `tools/` | Training and export of the handwriting model, cutting training lines from notes | Python (PyTorch) |
| `docs/` | The feature tour, served by GitHub Pages | One HTML file |
| `mac-receiver/` | The old upload server, no longer used | Python |

`README.md` describes every feature from the user's side. Read it before changing behaviour; keep it
up to date when you do.

### Where things live in the Android app (`android-app/app/src/main/java/com/notedrop/app/`)

- `editor/NotebookView.kt`: the canvas. Pen input, pages, lasso, erasing, gestures, pins to books.
  `BookView.kt` is the book beside the notes. `*Detector.kt` turn drawn tables, graphs and circuits into clean ones.
- `render/PageRenderer.kt`: paper templates and drawing pages to bitmaps and PDF. `Invert.kt` is the dark-page colour matrix.
- `model/`: the data. `Model.kt` (notes, pages, strokes), `NoteStore.kt` (saving, the index),
  `Books.kt` (books, pins, shared notebooks), `Exporter.kt` (PDF + Markdown into the vault), `Companion.kt` (the Markdown).
- `latex/`: reading handwriting. `HwRecognizer.kt` (the on-device model, ONNX Runtime), `MlInk.kt`
  (Google ML Kit as a second reader), `HwSpeller.kt` (word list), `LatexClient.kt` (maths to LaTeX with Claude).
- `sync/`: `Vault.kt` (where files go in the vault), `MacLink.kt` (the Mac link), `BookShare.kt` (book in a laptop's browser), `Prefs.kt` (settings).
- `ui/`: Compose screens. `EditorScreen.kt` holds the toolbar and most editor state; `LibraryScreen.kt` the library.

## Build and test

Android (JDK 17 and the Android SDK, platform 35):

    cd android-app
    JAVA_HOME=/path/to/jdk17 ./gradlew assembleDebug testDebugUnitTest
    adb install -r app/build/outputs/apk/debug/app-debug.apk

Unit tests are in `app/src/test` and run on the JVM; add one for any logic you can pull out of the UI
(see `PinsTest`, `SharedNotesTest`, `PenPaletteTest`). `app/src/androidTest` needs a device.

Mac (macOS 15+, Command Line Tools only):

    cd mac-app && ./build.sh        # makes build/Science Notes.app

The Mac app has test hooks driven by environment variables (`SCINOTES_HOST`, `SCINOTES_SNAPSHOT`,
`SCINOTES_TEST_*`, listed in `mac-app/README.md`), so most of it can be checked without a tablet. Test with a
copy under another bundle id so you don't touch the person's real app settings.

## Making it theirs

1. **The handwriting model is not in git.** `android-app/app/src/main/assets/hw/` (`hw_encoder.onnx`,
   `hw_step.onnx`, `hw_vocab.json`, `hw_spell.json`) is ignored, because it was trained on, and its word
   list built from, the owner's own notes. Without it the app runs, but reading handwriting
   (Type as I write, To text) has no model. Either:
   - train one on their own writing: cut lines from their notes with `tools/line_pairs.py`, train with
     `tools/hw_train.py`, build the word list with `tools/hw_lm.py` and `tools/hw_spell.py`, and export with
     `tools/hw_export.py export <checkpoint>` (writes into `assets/hw/`); or
   - make the app run without it (guard the loads in `HwRecognizer` and `HwSpeller`, and rely on ML Kit alone).
   The tools expect a Python env with PyTorch; the scripts' docstrings give the exact commands.
2. **Their notebooks and folders go in `tools/local.json`** (ignored). Copy `tools/local.example.json`
   and fill in their vault path, the Science Notes notebooks to cut lines from, and any Samsung Notes folders.
   `tools/local_config.py` reads it; never write these names into the code.
3. **The vault.** The tablet asks for the Obsidian vault folder once (Settings → Sync with Mac). Syncthing,
   set up by the person, keeps it the same on the Mac. The Mac app finds it by `.scinotes/link.key`, which
   the tablet writes, or they pick it with Science Notes → Choose Vault…. Folder names inside the vault are
   their courses; notes in a matching Science Notes folder go to `<course>/Handwritten/`.
4. **Claude for LaTeX and tags** uses the person's own Anthropic API key, typed into Settings on the tablet.
   Never put a key in the code, a file in the repo, or a test.
5. **Identity.** If they publish their own fork, change `applicationId` (and the Mac bundle id in
   `mac-app/Info.plist`) so it installs beside the original. Keep `namespace` unless you also move the sources.
6. **Their tablet.** Pages default to the screen's shape; S Pen button behaviour (the quick wheel, holding
   to erase) assumes a Samsung tablet. Other styluses work as a pen, without those extras.

## Rules that keep their notes safe

- **Their notes are the point.** Never delete or rewrite a person's notes, books or vault files unless they
  ask. Make test notes with an obvious name and remove only those.
- **Back up before installing.** Notes live in the app's private storage, and an uninstall deletes them.
  Before `adb install -r`, copy `files/notes`, `files/index.json` and `files/books` off the device
  (`adb exec-out run-as com.notedrop.app tar cf - …`), and check the important notebooks are unchanged after.
- **Don't install while they're writing.** Check what's in front (`adb shell dumpsys window | grep mFocusedApp`);
  if it's Science Notes, ask them to leave it first. Look at the screen before sending any input to the device.
- **Leave their settings as you found them** after a test (pen width, dark pages, reading mode and so on).
- **Only code goes in git.** No notes, PDFs, training data, models, logs, backups, keys or `local.json`;
  `.gitignore` covers these. Don't write personal names, note ids, folder or course names, home paths or
  device serials into code, tests, docs or commit messages: use generic examples ("QM", "Week 3").
- **Downloads.** Training data sets and large models are big; say what and how large, and ask first.

## How the parts talk

- Tablet → vault: every note is exported as a PDF plus a Markdown note (`Exporter`, `Companion`), only when it
  really changed. Syncthing carries the vault to the Mac.
- Mac ↔ tablet: the tablet runs a TCP server on port 8766, announced as `_scinotes._tcp` over Bonjour.
  One JSON object per line. The Mac proves it has the vault with an HMAC of a nonce using
  `.scinotes/link.key`. Message types are handled in `sync/MacLink.kt` and `mac-app/Sources/Link.swift`;
  change both sides together and keep old messages working.
- Book in a browser: `sync/BookShare.kt` serves the book on port 8765 to any browser on the same Wi‑Fi.

## Style of the code

- Comments say what a thing is for and why, in plain words; the user-facing strings are short and specific.
- Keep pure logic (pins, outlines, palettes, protocol parsing) in small objects with unit tests.
- Battery matters on a tablet: render pages once into bitmaps, save after a pause, and do nothing when
  nothing changed.
