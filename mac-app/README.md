# Science Notes for Mac

Read a PDF from your Obsidian vault on the Mac while its notes open on the tablet in Science Notes.

- **Tabs:** each book opens in its own tab (⌘O can pick several; ⌘T opens another, ⇧⌘W closes one, ⌃Tab / ⌃⇧Tab switch). Switching tabs doesn't change the notes on the tablet: click the **tablet icon** on a tab, **Open notes on tablet** in the toolbar, or ⇧⌘O to open that book's notes there. The icon is blue on the tab whose notes are on the tablet and orange while waiting for the tablet. The first book you open links by itself, and the linked book links again when you reopen the app. On other tabs the tablet's ink isn't shown, and highlights you make there wait on the Mac until that book is linked. Your tabs come back when you reopen the app.
- **Open** (⌘O) a PDF anywhere in the vault: a book, lecture slides, a paper. The tablet opens its notes in laptop mode (with the small floating page). The first time, the tablet adds it as a book from its own synced copy of the vault, so nothing is copied between the devices.
- What you write on the tablet is pinned to the page open on the Mac. Your highlights, pen writing and noted passages from the tablet are drawn on the Mac's pages (never saved into the PDF). A blue pencil badge marks pages with notes: click it to bring those notes up on the tablet. Tapping a book label on your notes turns the Mac to that page.
- **Sidebar** (⌥⌘S): **Pages** (thumbnails; click one to go there) or **Contents** (the book's chapters and sections, if the PDF has them).
- **Highlight** (⇧⌘H, the highlighter button, or right-click → Highlight): select text and it's highlighted in yellow, green, blue, pink or orange (the button's arrow picks the colour; ⇧⌘H uses the last one). Highlights are kept with the book's ink on the tablet, so they show on both. Made while the notes aren't linked, they wait on the Mac and go to the tablet the next time the book links. Right-click a highlight → **Remove Highlight**.
- **Zoom:** ⌘+ and ⌘− zoom, ⌘0 fits the page width again.
- **Search** (⌘F): finds words in the book's text. Results show in the sidebar with the words around them and their page, and every match is marked on the pages. Return or ⌘G goes to the next one, ⇧⌘G to the previous one.
- **Note this** (⇧⌘N, the toolbar button, or right-click): select text on the Mac and the passage is highlighted and a note on it starts on the tablet, as with the lasso there. The notes jump to where the note goes.
- **Full screen** (the toolbar button or ⌃⌘F): the pages use the whole screen: the sidebar steps aside, and the toolbar and tabs hide until you move the pointer to the top of the screen, where they slide down (the shortcuts keep working while they're hidden). Esc or ⌃⌘F leaves.
- **Send part of the screen to your notes** (⌥⇧⌘4 from any app, the camera button in the toolbar, or Tablet → Send Part of the Screen to Notes): the screen under the pointer freezes; drag a box around a slide, a figure, a formula or a web page, then **Send to Notes** (Return) puts it on the page open on the tablet, selected so you can move or resize it. **Copy** (⌘C) copies it instead, Esc cancels, and dragging again redoes the box. It works with any note open on the tablet, not only a book's notes. The first time, macOS asks to let Science Notes record the screen: allow it in System Settings → Privacy & Security → Screen & System Audio Recording (after rebuilding the app it may ask again).
- ← and → turn pages, and ⌘2 switches to two pages.
- The Mac finds the tablet on the Wi‑Fi by itself while Science Notes is open there (and for a minute after). It proves it shares your vault with the key Science Notes writes to `.scinotes/link.key`, which Syncthing brings to the Mac.
- After the link drops, the Mac relinks by itself only within 2 minutes. Otherwise click **Reconnect** in the toolbar (or ⇧⌘R): it looks for the tablet straight away and opens this book's notes there, so you don't need to reopen the book. (It doesn't happen by itself so the tablet doesn't jump to these notes while you're working on something else.)
- **Science Notes → Choose Vault…** if your vault isn't `~/Vault`.

The first time, macOS asks to let Science Notes find devices on your local network: allow it.

## Build

Needs only the Command Line Tools (no Xcode):

    ./build.sh        # makes build/Science Notes.app

Testing without a tablet: `SCINOTES_HOST=127.0.0.1:<port>` connects straight to a stand-in, and `SCINOTES_SNAPSHOT=<file.png>` saves pictures of the open page, and `SCINOTES_TEST_SEARCH=<words>` searches and sends the first match with Note this (with `SCINOTES_TEST_HL=1` it highlights the match and removes it again; `=keep` keeps it), `SCINOTES_TEST_TABS=<pdf>` checks that switching tabs leaves the tablet alone, and `SCINOTES_TEST_FS=1` goes full screen and reports what fills the screen, `SCINOTES_TEST_BOX=<in.png>:<out.png>` draws the screen box over a picture, and `SCINOTES_TEST_SHOT=<png>` sends a picture to the tablet once linked. Needs macOS 15 or later.
