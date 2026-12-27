# Product brief: PDF Toolkit for Android

## Product

PDF Toolkit as a native Android app in one offline APK, for phones, tablets, foldables, Chromebooks and desktop windows (DeX, desktop windowing). It opens as a PDF viewer. Editing is a mode the user switches on, in place, on the same page and at the same zoom. Merge & Pages is the third screen. The app has no WebView, no server, asks for no network permission and makes no network request.

The engine is a Kotlin port of `packages/pdf-core` (decided by the owner on 2026-12-25: option B, no WebView and no JS runtime). The web version in `~/pdf_editor` stays as it is, and it is the reference: its fixtures, its tests and the output of its engine decide whether the port is right.

## Architecture

```
core   Pure Kotlin, no android.* or androidx.* imports, tested on the JVM. The port of
       pdf-core and shared: PDF objects, parser and writer, content streams, crypto, fonts,
       page model, table detection, edits, incremental save, merge and arrange. Also the
       pixel algorithms the web editor runs in the browser (rasterGrid.ts, background.ts,
       detectSkew), working on plain IntArray pixels.
app    Compose UI and Android I/O: launcher, viewer, editor, Merge & Pages; intents, file
       copies, saving, sharing, recent files, recovery; PdfRenderer for pixels; system fonts.
       Depends on core; core never depends on app.
```

Same module rules as Patchbrush: algorithms live only in `core`, `core` takes and returns plain arrays and its own types, `app` converts to and from `Bitmap`, `Uri` and `android.graphics.fonts.Font`.

### What the port replaces

pdf-core is 8,965 lines of TypeScript (with `shared`). The browser part of the editor that computes geometry or pixels is another ~860 lines (`tableMesh.ts` 462, `rasterGrid.ts` 263, `background.ts` 138). The UI is 5,140 lines of React. Three libraries do work the port has to replace:

| Library | What pdf-core uses (counted in `packages/pdf-core/src`) | Kotlin replacement |
| --- | --- | --- |
| pdf-lib | The object model: `PDFDict`, `PDFName`, `PDFRef`, `PDFArray`, `PDFStream`, `PDFNumber`, `PDFString` (106 `lookup` calls); `PDFDocument.load/create`, `register` (12), `flateStream` (7), `decodePDFRawStream` (6), `addPage` (7) and `insertPage`, `copyPages`, `PDFObjectCopier` (4), `save` (6), `embedFont` with subsetting (1, in `edit/apply.ts:77`) | Our own object layer in `core`: lexer, objects, xref tables and streams, object streams, filters, object copier, full writer. The incremental writer is already pdf-core's own (`save/incremental.ts`, 81 lines). See D2 for the alternative |
| fontkit (two copies) | TrueType/OpenType parsing, glyph outlines (`path`, `commands`, `bbox`: 106 uses), advances, `unitsPerEm`, cmap (`glyphForCodePoint`, `characterSet`, `_cmapProcessor`), `layout`, and through `embedFont` the TrueType subsetter. Bare CFF goes through fontkit wrapped as `OTTO` (`fonts/cff.ts`) | Our own sfnt reader in `core`: cmap 4/12/13, glyf and loca (quadratic outlines), hmtx, head, OS/2, name, post, the CFF Type2 charstring interpreter, and a glyf subsetter. Type1 (`fonts/type1.ts`) and bare CFF headers are already pdf-core's own code |
| pdf.js | In pdf-core: decoding DCT, JPX, CCITT and JBIG2 images (`edit/imageCrop.ts`). In the web editor: drawing pages, and the renderings that table setup, background colour, Straighten and the page flow measure | An `ImageDecoder` interface in `core`: `app` decodes JPEG with `BitmapFactory`, JVM tests with `javax.imageio`. Images neither can decode (JPX, JBIG2, CCITT) are drawn whole under the clip, as rotated scans already are. Page pixels come from PdfRenderer in `app` |

Node-only code maps to the JVM with no dependency: `node:crypto` → `java.security.MessageDigest` (MD5, SHA-1, SHA-256/384/512) and `javax.crypto` (AES-128/256-CBC, RC4 as `ARCFOUR`), all available on Android. `node:fs` and fc-list → the `FontSource` interface (below). `Buffer` → `ByteArray` and `ByteBuffer`. `zlib`/pako → `java.util.zip.Deflater`/`Inflater`.

### The reference and how parity is checked

The TypeScript engine stays the reference. `scripts/export-goldens.sh` runs it from `~/pdf_editor` (read-only) and writes into this repository:

- `fixtures/`: copies of the fixtures, plus a 300-page file built from them with `mergePdfs`.
- `golden/models/<fixture>.json`: `analyzePdf` page models. Element IDs are deterministic (`p0-s0-op123`), so the Kotlin models must be equal, not just similar.
- `golden/edits/<case>.json` and `.pdf`: for each case in `scripts/golden-cases.json` (a fixture and an op list, covering the op lists of `packages/pdf-core/test/*.test.ts`, 60 tests), the output bytes, reports and page models of `applyEdits`.
- `golden/renders/<fixture>-p<n>.png`: pdf.js renderings at 4 px/pt for the pixel algorithms (the same renderings the web editor measures).

M0 starts `scripts/golden-cases.json` with 15 edit cases (S1, S2, S3 including composed glyphs, moves, deletes, new text, styles, row and column edits, zebra and image tables, arrange) and one merge. Each later milestone adds the cases its gate needs (scanned tables, paging and deskew in M6 and M7).

Byte-for-byte output is the target for edits that add no font (S1, moves, deletes, table structure, arrange, merge): the content-stream serializer and the incremental writer are pdf-core's own code, and Java's `Deflater` is zlib, which pako reproduces (inferred: checked in M1). Edits that embed a subset (S2, S3) are checked by structure instead: the same ops, the same fonts and glyph IDs used, equal page models after re-analysis, and the same text. The subsetter's bytes differ from fontkit's.

### Measurements

The reference engine, run on the dev machine (x86-64, Node 22). A phone is slower, and so may be the first version of a port. The port's own times are measured in M1 and M3.

| File | Pages | analyzePdf (Node, cold) | One applyEdits |
| --- | --- | --- | --- |
| cyrillic-subset.pdf | 1 | 25 ms | |
| zebra-table.pdf | 1 | 66 ms | |
| scanned-table-skewed.pdf | 1 | 2 ms | |
| latin-standard14.pdf | 2 | 18 ms | |
| 301 pages merged from fixtures | 301 | 479 ms | 0.52 to 0.61 s |

On the 301-page file the page models are 976 KB of JSON, and every edit analyses all pages again. The port keeps this semantics first (golden parity), then caches the analysis of pages an edit does not touch (M3 gate).

pdf.js on the same 301-page file in headless Chromium, as a baseline for the native viewer: open 0.94 s, first page at phone width (945 px) 233 ms, later pages 28 ms each, text of all pages 1.08 s.

### Viewer: PdfRenderer for pixels

| | PdfRenderer (API 21+) | Where the rest comes from |
| --- | --- | --- |
| Page pixels, tiles for deep zoom | `Page.render(bitmap, destClip, matrix, mode)`, API 21 | |
| Text selection and copy | API 35+ only | `core`'s text runs, with per-glyph boxes from its interpreter |
| Search | API 35+ only | `core`'s text runs |
| Links, outline, page labels | API 35+ only (links); outline and labels not offered | `core`'s object layer |
| Password-protected files | API 35+ only | `core` decrypts, as the server does, and PdfRenderer opens the decrypted private copy |

So minSdk stays 26 with no PDFium dependency (D7). PdfRenderer is PDFium inside Android, and its version depends on the Android release: rendering differences between devices go on the device checklist. pdf.js and PDFium also anti-alias differently, so the pixel algorithms are tested on the pdf.js goldens, with tolerances fixed in M6, and checked on PdfRenderer output on a device.

### Fonts on Android

Font lookup today walks folders and calls fc-list. In the app, `core` sees fonts only through `FontSource` (`list(): List<FontFace>`, `bytes(face): ByteArray`), and `app` provides three sources:

1. Bundled subset, as APK assets. The index (names, style, serif/mono class, licence, fsType embedding rights, cmap coverage: what `lookup.ts` computes) is built once on first use and cached in app storage. A face's bytes are read only when S2 or S3 needs it, or when the font picker draws its sample.
2. Android system fonts: `SystemFonts.getAvailableFonts()` on API 29+, `/system/fonts` on 26 to 28. On most devices they include Roboto, Noto for many scripts and Noto CJK, so S3 falls back to CJK glyphs without bundling Noto CJK (250 MB). Licences come from the name table as today, so non-free OEM fonts show ⚠ and faces whose fsType forbids embedding are crossed out (verify on a device).
3. User fonts: "Add font…" in the font picker opens the system file picker (TTF, OTF, TTC). The file is copied to app storage and ranked first, as the fonts/ folder is today.

### APK size and the font set

The 15 bundled families are 53.4 MB of TTF, 25 MB compressed in an APK. The proposal keeps four styles (Regular, Bold, Italic, Bold Italic) of the families S2 maps to by metrics (`lookup.ts:38-44`) and Noto Sans and Serif as S3 fallback (Latin, Cyrillic, Greek):

| Family | Replaces | 4 styles, raw | Deflated |
| --- | --- | --- | --- |
| Arimo | Arial, Helvetica | 1289 KB | 762 KB |
| Tinos | Times New Roman, Times | 2154 KB | 1139 KB |
| Cousine | Courier New, Courier | 1151 KB | 648 KB |
| Carlito | Calibri | 2507 KB | 1051 KB |
| Caladea | Cambria | 305 KB | 159 KB |
| Gelasio | Georgia | 416 KB | 226 KB |
| Noto Sans | fallback | 2486 KB | 1192 KB |
| Noto Serif | fallback | 2031 KB | 1014 KB |
| Total | | 12.3 MB | 6.1 MB |

Dropped: Inter, IBM Plex Sans and Mono, JetBrains Mono, Source Sans 3, Source Serif 4 (no metric aliases) and Roboto (a system font on every Android device). Users who want them add them as user fonts. Non-embedded standard-14 fonts need the files pdf.js bundles for them (Liberation and Foxit, 804 KB) so that `core` measures and draws them as the web version does.

Estimated release APK: Compose shell with R8 ~2.4 MB (reference: `patchbrush-release.apk`, 2.36 MB; inferred), `core` ~1 MB (inferred), standard-14 fonts 0.8 MB, the fonts above 6.1 MB: about 10 MB, against about 29 MB with all 15 families.

### Risks

- Size of the port: about 9,000 dense lines of engine plus the object layer and font code that pdf-lib and fontkit provide today. The milestones cut it so that each one ships something usable and is checked against goldens.
- Edit latency on large files (above): the cache of untouched pages is part of M3.
- PdfRenderer differs between Android versions and draws some files differently from pdf.js. The editor's measurements on pixels (scanned tables, background colour, Straighten) can drift by a pixel or two. Device checklist.

## Intent table

| Entry | Data | Opens |
| --- | --- | --- |
| Launcher | none | Launcher screen: recent files, Open, Merge |
| `ACTION_VIEW` | `application/pdf` | Viewer |
| `ACTION_SEND` (Share from any app) | `application/pdf` | Edit mode, page 1 |
| `ACTION_EDIT` | `application/pdf` | Edit mode, page 1 |
| `ACTION_SEND_MULTIPLE` | PDFs | Merge & Pages with the files in the order received |

Each filter also matches `content:` and `file:` URIs whose path ends in `.pdf` when the type is `application/octet-stream` or missing. `ACTION_SEND_MULTIPLE` takes the PDFs and says how many other files it left out. Until edit mode exists (M5), `ACTION_SEND` and `ACTION_EDIT` open the viewer.

## Saving rules

- A shared URI's read grant ends with the activity. On receipt the bytes are copied to app-private storage off the main thread, with progress and Cancel. Everything reads the private copy.
- Save never overwrites the file that was opened, even when the sending app gave write permission. The first Save opens the system "create document" dialog with `<name>-edited.pdf`. The document is then that new file, and later Saves overwrite it. Before each later Save, the new file's previous bytes are kept until the write is confirmed. If the write fails, they are written back and the user is told. A file saved here and opened again from the recent list counts as opened: its first Save asks again. A file Merge & Pages has just exported is the app's own, and Save overwrites it (owner, 2026-12-26).
- Save, Share and Print run one at a time: while one is writing, the others can't start.
- After a successful save, a snackbar says "Saved <name>".
- Share sends the edited file through a FileProvider.
- The saved file is what the web version's *Download* produces: `arrangePages` applied, an incremental update otherwise.
- The top bar shows an unsaved-changes mark. Back, a new intent, and opening a recent file while there are unsaved changes ask: Save, Discard, Cancel.
- Recovery data is the private copy, the op list and the revision, written off the main thread after each edit. After process death the document reopens in the same mode, page and zoom.
- Private copies and recovery data are deleted on save, on discard, and 7 days after the last change (D5).
- Recent files keep the URI, name, page, zoom and a thumbnail. An entry whose grant has lapsed asks the user to open the file again from its app.

## Milestones

Each milestone also has to pass every earlier gate. Every pure-Kotlin step lives in `core` with JVM tests.

| | Scope | Gate (a program decides) |
| --- | --- | --- |
| M0 | Foundations: Gradle project with `core` and `app`, `scripts/check.sh`, `scripts/export-goldens.sh`, fixtures and goldens committed | check.sh passes; `scripts/export-goldens.sh --check` finds the committed goldens up to date; an `android.*` import in `core` fails the build; a unit test reads the merged manifest and fails on `android.permission.INTERNET` |
| M1 | Read: object layer, parser (xref tables and streams, object streams, broken xref recovery), filters, crypto, content parser, fonts (encodings, ToUnicode, sfnt, CFF, Type1), interpreter, text runs, boxes, table detection, PieceInfo | For every fixture and the 300-page file, `core`'s page models equal `golden/models` as JSON; the ports of `parser.test.ts`, `model.test.ts`, `ranges.test.ts` pass; an untouched file written by the full writer re-parses to equal models; time on the 300-page file recorded |
| M2 | Android shell and viewer (below) | Below |
| M3 | Edit engine: reduce, layout, S1/S2/S3, text removal, moves, new text, background fill, incremental save, `FontSource` and the bundled subset; cache of untouched pages | Every case of `golden/edits` without tables or paging: byte-identical output for S1, moves and deletes; equal reports and re-analysed models for S2/S3; the port of the matching `edit.test.ts` cases passes; with the cache, the second edit on the 300-page file analyses only its page (counted) |
| M4 | Intents and saving (below) | Below |
| M5 | Edit mode, touch first (below) | Below |
| M6 | Tables: setup mesh, structural edits, regeneration, scanned tables with crops, the Table tool, `rasterGrid` and `background` on pixels | All table cases of `golden/edits` (byte-identical where no font is embedded); the pixel algorithms on `golden/renders` give the reference results (exported with the goldens) within the M6 tolerances; Roborazzi screenshots of the Table tool at 360 and 1280 dp |
| M7 | Pages: Merge & Pages (order, rotate, blank, duplicate, delete, export as one PDF, each file, or every N pages in a zip), arrange, page flow, Straighten | `merge.test.ts` port and the merge, paging and deskew cases of `golden/edits` pass; Robolectric runs `ACTION_SEND_MULTIPLE` with three fixtures and the merged file's page models equal the golden merge |
| M8 | Desktop and foldables: DeX, desktop windowing, Chromebooks, mouse and keyboard (the web shortcuts, right-click menu), drag and drop of PDFs, Ctrl+V | Robolectric recreates the activity at 5 window sizes and finds the same document, mode, page and zoom; Compose UI tests run the M5 flows with mouse and key events only |
| M9 | Release: R8 build, accessibility, licence screen with the bundled fonts | `scripts/size-check.sh` fails above 15 MB; Compose accessibility checks (Espresso `AccessibilityChecks` through Robolectric) report nothing on viewer and editor; the release APK passes every device checklist |
| M10 | Printing (added by the owner on 2026-12-25): Print in the viewer and editor menus (Ctrl+P), through `PrintManager` with a `PrintDocumentAdapter` that writes the current document as saved (edits applied, `arrangePages` applied) and the page ranges the print dialog asks for | Robolectric: the adapter's `onLayout` reports the page count of `merged-300.pdf`, and `onWrite` for pages 2-4 writes a PDF whose page models equal pages 2-4 of the golden models; printing an edited document writes the bytes Save would write |
| M11 | Form filling (added by the owner on 2026-12-25): text fields, check boxes, radio buttons, combo and list boxes of AcroForm files, filled in edit mode and saved with the other edits (below) | Below |
| M12 | Visual signatures and flattening (added by the owner on 2026-12-26, below) | Below |
| M13 | XFA layout engine (added by the owner on 2026-12-26): dynamic XFA forms laid out, shown and filled like AcroForms (below) | Below |
| M14 | FormCalc scripts (added by the owner on 2026-12-26): calculate, validate and initialize scripts of dynamic XFA forms run (below) | Below |
| M15 | XFA drawing and binding gaps (added by the owner on 2026-12-26, below) | Below |

### M2: Android shell and viewer

The launcher screen, the viewer mode and the shell.

- One activity, Compose. `configChanges` covers orientation, screenSize, smallestScreenSize, screenLayout, density, keyboard, keyboardHidden, navigation and uiMode, so rotation, folding and DeX do not reload the document. No orientation lock, `resizeableActivity="true"`, no network permission.
- Viewer mode is the default screen and shows no editing controls:
  - continuous vertical scroll, pinch zoom, double-tap zoom to the column, fit width;
  - page thumbnails, "page n / N" with go-to-page (page labels when the file has them, as `labelled.pdf`), outline when the PDF has one;
  - find in the document, text selection and copy, links (internal ones scroll; external ones ask, then open another app);
  - password prompt for encrypted files; a clear message for damaged files;
  - recent files on the launcher screen; reopening a file returns to its last page and zoom;
  - one Edit button that switches to edit mode in place (from M5; until then it is hidden).
  - full immersive reading (added by the owner on 2026-12-25): a tap on the page hides the app bars and the system status and navigation bars together, and a tap or an edge swipe brings them back. Bars shown by a swipe hide again by themselves. Find, selection, the password prompt and dialogs keep the bars shown;
  - a draggable scroll handle with a page bubble for files with 2 or more pages (added by the owner on 2026-12-25): dragging it jumps through the document, and the bubble shows "page n / N", or the page label when the file has labels. It works with touch and mouse drag, and keyboard users get the same jump from go-to-page.
  - draggable selection handles on find results (added by the owner on 2026-12-25): a match found by find can be turned into a selection, and its start and end handles drag to extend or shrink it, then copy works as for any selection;
  - night reading (added by the owner on 2026-12-25): text and vector content are shown inverted, while photos and other images keep their own colours.
- Layouts follow the window width (compact under 600 dp, medium 600 to 839, expanded from 840), never the device type. Every action works by touch and by mouse and keyboard.
- Pages render lazily, off the main thread, and off-screen bitmaps are released. Opening the 300-page fixture must not render or analyse every page: text runs for search are extracted page by page, cancellably.

Gate:
- check.sh passes.
- Robolectric tests cover the launcher screen (empty, with recent files, an entry whose grant lapsed) and the viewer state: scroll, zoom, find, go-to-page, the outline, a link, the password prompt and a damaged file; immersive mode on and off (bars kept while find is open); the scroll handle hidden for 1 page, and dragging it to a position shows the right page in the bubble and lands there. PdfRenderer is behind an interface, faked in these tests.
- `core` tests: search and selection on `cyrillic-subset.pdf` and `turkish-subset.pdf` return the golden text and boxes; links and outline of the 300-page fixture match its 185 outline items.
- On the 300-page fixture, a test counts render and extract calls: at most 5 pages rendered after opening.
- Night reading (added to the gate by the owner on 2026-12-25): a `core` test runs the night filter on a page bitmap with the image areas the interpreter reports, at a given scale and page rotation. On `image-table.pdf` every pixel inside an image area is unchanged and every pixel outside is inverted; on `scanned.pdf`, a full-page scan, no pixel changes. A Robolectric test switches night reading on and off.
- Roborazzi screenshots at 360×800 and 1280×800 dp, plus `image-table.pdf` in night reading at 360×800.

### M4: Intents and saving

How files arrive and how they are saved, exactly as the intent table and the saving rules above. The mode and the document survive rotation (no recreation) and process death (restore from the private copy and the op list).

Gate:
- Robolectric starts the activity with each of the four intents (plus `application/octet-stream` with a `.pdf` path) and asserts the mode, the file list and its order.
- A read-only URI: Save goes to the create-document dialog with `<name>-edited.pdf`.
- A writable URI is overwritten; when the write fails half-way (a test provider that throws), the original bytes are back.
- The activity is recreated, and the process is killed and restored, with pending edits (ops made through `core`, from M3): same mode, ops, page and zoom.
- After save and after discard the private copy is gone; a copy older than the TTL is deleted at start.
- check.sh passes.

Verify on a device: Share and "Open with" from Media Viewer, Files, Gmail and Chrome.

### M5: Edit mode, touch first

The editor is designed for a finger in a 360 dp window, then gets mouse and keyboard paths with the web version's shortcuts (completed in M8). Text editing, moves, new text, background fill, find and replace, undo and redo, the Changes list and the font picker, on top of M3.

- Tap selects a box, a second tap edits it, long-press opens a menu with the actions that are hover buttons or shortcuts on the web (delete, duplicate, style).
- One finger on a selected element drags it, one finger elsewhere scrolls, two fingers zoom and pan in every tool.
- Handles and buttons are at least 48 dp. Snapping works as on the web (5 px, page and element edges and centres) with a toggle instead of Alt.
- Compact width: tool bar at the bottom; Inspector, Changes, the font picker and the page list are bottom sheets. Expanded width: panels at the side, as the web layout.
- The on-screen keyboard never covers the text being edited; Done applies, Back cancels.
- Undo, redo, save and "back to viewer" are always visible. The strategy badge (S1/S2/S3, missing glyphs) opens on tap.

Every feature in `~/pdf_editor/docs/editor.md` is listed in the milestone report as: works by touch, comes in M6 or M7, or not reachable by touch with the reason. Nothing stays in the last group without the owner's agreement. Proposed for that group: arrow-key nudges (drag does the same) and Tab through boxes (tapping does it).

Gate:
- Compose UI tests (Robolectric) with touch input at 360×800 dp: fix a typo, move a box, add text with a chosen font, undo all, save. The saved bytes equal the matching golden edit.
- Roborazzi screenshots of edit mode at 360×800 and 1280×800 dp.
- check.sh passes. The device checklist is reported.

### M11: Form filling

Added by the owner on 2026-12-25. It builds on M3 (incremental save), M4 (saving) and M5 (edit mode), so it comes after M5; it does not depend on M6 to M10.

- Fields of an AcroForm file: single and multi-line text (with max length and comb), check boxes, radio groups, combo boxes (with typed entry when the field allows it) and list boxes. Read-only fields are shown and not editable; required fields are marked.
- The viewer shows the fields' current appearance. Filling happens in edit mode: a tap on a field focuses it, the keyboard or a picker edits it, Tab and Shift+Tab move through fields in the file's order with a keyboard.
- Each change is one op in the op list, like every other edit, so undo, redo, the Changes list, recovery after process death and printing (M10) cover it.
- Saving writes the new /V values and regenerates the appearance streams of the changed fields with the field's /DA font and size, as an incremental update. A field whose font has no glyph for a typed char uses the M3 font fallback and shows the same missing-glyph badge as text edits.
- Not done: running form JavaScript (format, validate, calculate: the values are saved as typed, and the milestone report says which fixture fields have scripts), XFA forms, signature fields, creating or deleting fields, flattening.
- The reference engine has no form support, so the reference for this milestone is pdf.js 5.4.624 from `~/pdf_editor`: its `getFieldObjects` reads the fields, and its `annotationStorage` with `saveDocument` fills them. A `fixtures/forms.pdf` built with pdf-lib in `export.mts` (every field type, a multi-line and a comb field, a read-only field, a non-Latin value) and its `golden/forms/` set need the owner's OK when the milestone starts.

Gate:
- `core`: reading the fields of `forms.pdf` gives pdf.js's `getFieldObjects` names, types, values, options and flags.
- `core`: after filling every field, the saved file read back by pdf.js (exported with the goldens) gives the filled values; the bytes before the incremental update are the original file's.
- Compose UI tests (Robolectric) with touch input at 360×800 dp: fill a text field, tick a check box, pick a radio button and a combo box entry, undo one, save; the saved file's fields equal the golden values.
- Roborazzi screenshots of a filled form in edit mode at 360×800 and 1280×800 dp.
- check.sh passes. The device checklist is reported.

### M12: Visual signatures and flattening

Added by the owner on 2026-12-26, after M11. No cryptographic signatures: a signature field gets an appearance and stays unsigned.

- A signature is drawn on a pad (finger, stylus or mouse; stored as ink strokes) or picked from a file (PNG or GIF with transparency, or JPEG). Every signature used is kept in app storage for next time and can be forgotten.
- A tap puts it into the signature field under it (the widget's appearance) or on the page there; a placed one is moved by a drag, resized by its corner and deleted.
- Flatten form (edit menu, confirmed): every widget's appearance is drawn into its page and the fields are removed.
- Each change is one op (`placeSignature`, `removeSignature`, `flattenForm`), as every other edit.
- Reference: pdf-lib 1.17.1's `embedPng`, `embedJpg`, `drawImage` and `PDFForm.flatten` on a document loaded and saved incrementally by the reference engine (`scripts/goldens/sign.mts`). `fixtures/signature.pdf`, `signature.png` and `signature.gif` come from `export.mts` (owner's OK, 2026-12-26).

Gate:
- `core`: every case of `golden-cases.json`'s `signatures` gives `golden/signatures/<name>.pdf` byte for byte: flattening forms.pdf, ink and a PNG in the signature field and on the page, a signature then a flattening.
- `core`: a filled and flattened form has no fields left and draws every widget; a GIF goes in as a PNG would, with its transparent colour as the soft mask.
- Compose UI tests (Robolectric) with touch input at 360×800 dp: draw a signature, place it in the field, place a picked image on the page, flatten, undo one, save; the saved field has an appearance and no /V, the page image its soft mask.
- Roborazzi screenshots of the Sign sheet at 360×800 and 1280×800 dp; the accessibility checks pass on it.
- check.sh passes. The device checklist is reported.

### M13: XFA layout engine

Added by the owner on 2026-12-26, after M12 and the hybrid XFA step. A dynamic XFA file has no form on its pages (they hold the fallback text); the form is the XML template, laid out from its data.

- `core` parses the XFA packets (template, datasets, config, localeSet), binds the data to the template (SOM paths, normal/global/none binding, repeating subforms from the data through `occur`) and lays it out: subforms as position, tb, lr-tb, rl-tb, table and row; pageSet, pageArea and contentArea with pagination; draws (text, XHTML rich text, line, rectangle, image); fields (text, numeric, date shown as text, check button, choice list, exclGroup; buttons drawn and inert); captions, borders, margins, fonts through `FontSource`.
- The laid-out form becomes an in-memory PDF: static pages with the draws, captions and borders as content, and an AcroForm widget per field. The viewer (PdfRenderer) and M11's fill UI work on it unchanged. A value that changes the layout (data rows, a growing field) lays the form out again.
- Saving writes the values into the original file's XFA datasets as an incremental update; the file stays dynamic XFA. Each fill is one op, as every other edit.
- Not done: FormCalc (M14) and JavaScript scripts, adding or removing instances by the user, XFA signatures, saving the laid-out pages as a static AcroForm file.
- Reference: pdf.js 5.4.624 (a reference only; it is not run in the app). Its worker lays the form out (`allXfaHtml`); its `XfaLayer`, in the reference checkout's Playwright Chromium, gives every field's and draw's box on the page, with the fixtures' fonts loaded from `fonts/`. Its pure-XFA `saveDocument` gives the filled datasets.
- Fixtures from `export.mts` (owner's OK, 2026-12-26), hand-written templates: `xfa-flow` (tb flow over 3 pages, a repeating subform bound to 25 data rows), `xfa-position` (positioned layout with captions, borders, a line, an image and every field type), `xfa-table` (table and row layout), `xfa-rich` (XHTML rich text in two fonts).

Gate:
- `core`: for every XFA fixture, the page count and every field's and draw's page, box (within 0.5 pt), name and value equal pdf.js's (`golden/xfa-layout/`).
- `core`: filling the fields of `golden-cases.json`'s `xfaLayout` cases gives the datasets pdf.js saves for them.
- Compose UI tests (Robolectric) with touch input at 360×800 and 1280×800 dp: open `xfa-flow.pdf`, fill a text field, a check button and a choice list, save; the saved datasets equal the golden ones. Roborazzi screenshots of the laid-out form.
- check.sh passes. The device checklist is reported.

### M14: FormCalc scripts

Added by the owner on 2026-12-26, after M13. No reference runs FormCalc: the pdf.js build has no FormCalc code. The expected values are the examples of Adobe's FormCalc reference and values worked out from the fixtures' own data, written into the tests.

- `core` has a FormCalc parser and interpreter with no I/O: Get, Post, Put and the URL functions aren't there, and a script stops after a step limit.
- The language: numbers, strings, null, the operators, if, while, for, foreach, do, var, func, break, continue.
- Built-ins: Sum, Avg, Count, Min, Max, Abs, Round, Floor, Ceil, Mod; Concat, Left, Right, Len, Lower, Upper, Ltrim, Rtrim, Substr, Replace, Str, At; Exists, HasValue, Oneof, Within.
- References: `$`, a field's name searched up from the script's container, `a.b[2]`, `row[*].qty`, `rawValue`, `$form`, `$data`, `$record`.
- On a dynamic XFA form: initialize events run when the file is opened, calculate scripts run again after each change until no value changes (at most 10 passes), and validate scripts run on fields with a value. A failing field gets a red frame and its message (the form's, or "The value of "<caption>" isn't valid"). A calculated field is read-only, as in Acrobat (owner, 2026-12-26).
- Calculated and initialized values are drawn on the form and saved into the datasets.
- Not done: JavaScript, click and other events, scripts of hybrid forms, method calls (`xfa.host.messageBox()`), relative indexes, dates, picture clauses, the calculate's `override` attribute. The script notice counts only the scripts that don't run.

Gate:
- `core`: a table of the reference's examples (function, arguments, result) passes; the language's statements give their values; an endless loop stops at the limit with an error.
- `core`: `xfa-flow`'s total shows the sum of its rows on opening and after a row changes, and saves it; `xfa-position`'s age under 18 fails its validate.
- Compose UI tests (Robolectric) with touch input at 360×800 and 1280×800 dp: a row's quantity changed updates the total on screen, and the saved datasets hold it; an age under 18 shows the message. Roborazzi screenshots.
- check.sh passes.

### M15: XFA drawing and binding gaps

Added by the owner on 2026-12-26, after M14.

- Drawn: arcs, rounded corners, border, fill and text colours; buttons (drawn, inert); image fields with their image; signature fields as boxes.
- Binder: setProperty, bindItems (choice-list items from the data), references over template and form nodes.
- Not done: barcodes and picture clauses (pdf.js doesn't do them either).
- A new fixture, `xfa-extras`, uses all of these (owner's OK needed for the fixture and its goldens).

Gate: as M13's on `xfa-extras`: every field's and draw's page, box (within 0.5 pt), name and value equal pdf.js's; check.sh passes.

### M16: XFA picture clauses

Added by the owner on 2026-12-27, after M15. pdf.js ignores pictures, so the expected values are written in the tests.

- `core` formats and parses `date{}`, `time{}`, `num{}` and `text{}` pictures, with alternatives, `null{}`, `zero{}` and the locale's own patterns.
- A field's pictures: display (format) on the page, edit (ui) in the field bar, data (bind) between the field and the datasets, validate (formatTest) marking a bad value. Typed text that no picture reads is kept as typed.
- Locales from the form's localeSet, en_US built in for a form without one (owner, 2026-12-27).
- FormCalc's date, time and picture functions: Date, Date2Num, DateFmt, IsoDate2Num, Num2Date, Time, Time2Num, TimeFmt, Num2Time, Format, Parse, and `formattedValue` (owner, 2026-12-27).
- A new fixture, `xfa-picture`, uses all of these (owner's OK, 2026-12-27).

Gate:
- `core`: every symbol formats and parses; the FormCalc reference's date examples pass; `xfa-picture`'s boxes are within 0.5 pt of pdf.js's, its fields show and edit the formatted values, and a fill saves the expected data as an incremental update.
- Compose UI tests (Robolectric) with touch input at 360×800 and 1280×800 dp: a date edits in its edit format, typed values recalculate and save in the data's format, a bad postcode shows its message. Roborazzi screenshots.
- check.sh passes.

### M17: XFA breaks, overflow, areas, rotate and anchors

Added by the owner on 2026-12-27, after M16: the layout features M13 left out.

- breakBefore, breakAfter and break: to a page area or a content area, with startNew, a target by id or SOM, and the break's leader and trailer.
- overflow: a subform that runs onto the next content area repeats its leader there and adds its trailer where it ends, as pdf.js does.
- keep intact, subformSet and area. keep next and previous, and bookend, do nothing in pdf.js, so they do nothing here.
- rotate (quarter turns) and anchorType, as pdf.js's CSS transforms place them (owner, 2026-12-27).
- New fixtures `xfa-breaks` and `xfa-rotate` use all of these (owner's OK, 2026-12-27).

Gate:
- `core`: `xfa-breaks`'s and `xfa-rotate`'s page counts, boxes (within 0.5 pt) and values are pdf.js's, and a fill saves the datasets pdf.js saves, as an incremental update.
- Compose UI tests (Robolectric) with touch input at 360×800 and 1280×800 dp: the form shows 4 pages and a fill by touch saves pdf.js's datasets. Roborazzi screenshots.
- check.sh passes.

## Out of scope

- OCR of scanned pages (as in the web version).
- Bundled CJK fonts (system fonts cover the CJK fallback).
- Creating forms (filling them is M11), annotations, cryptographic signatures (visual ones are M12), redaction.
- PDF JavaScript and XFA JavaScript. XFA beyond the hybrid fill, M13's layout engine, M14's FormCalc, M15, M16 and M17.
- Cloud storage, accounts, sync, telemetry, any network use.
- Android TV.
- Changes to `~/pdf_editor`: it is read-only from this project.

## Only a device can verify

- [ ] Open, scroll and zoom of the 300-page fixture: no blank pages after fast flings, memory below the app's heap limit.
- [ ] Time to open the 300-page fixture in edit mode, and the time of one edit with the page cache.
- [ ] PdfRenderer output on Android 8, 11, 14 and 15+ against the pdf.js goldens: fixtures that look different.
- [ ] Pinch and double-tap zoom feel and sharpness at 400 %; text selection handles; the copy menu.
- [ ] Rotation, fold and unfold, split screen, DeX and desktop windowing keep the document, mode, page and zoom.
- [ ] Share and "Open with" from Media Viewer, Files, Gmail and Chrome; `ACTION_SEND_MULTIPLE` from Files keeps the order.
- [ ] Save of a file from Files (writable grant) and from Gmail (read-only) both open the create-document dialog; a second Save overwrites the new file.
- [ ] Process death with unsaved edits ("Don't keep activities", `adb shell am kill`) restores the document.
- [ ] System fonts are readable, OEM fonts show their licence, a CJK character in new text falls back to a system Noto CJK face.
- [ ] The on-screen keyboard never covers the edited text in portrait, landscape and floating keyboard modes.
- [ ] Mouse, touchpad and keyboard on DeX or a Chromebook: right-click, Ctrl + wheel zoom, all shortcuts.
- [ ] TalkBack reads the viewer controls and the page number.
- [ ] Immersive reading: status and navigation bars hide and come back with taps and edge swipes, with gesture and 3-button navigation, display cutouts, and in split screen and DeX.
- [ ] The scroll handle drags smoothly through the 300-page fixture without blank pages, and the page bubble stays readable.
- [ ] Selection handles on a find result drag smoothly with a finger and a mouse, and stay on the text at 400 % zoom.
- [ ] Night reading: photos keep their colours on scanned and mixed pages, and inverted text stays sharp while scrolling and zooming.
- [ ] Printing to a real printer and to "Save as PDF": the page range, page size and orientation of each page.
- [ ] A filled form opens with the values and appearances in Adobe Acrobat Reader, Chrome and Google Drive's viewer; the keyboard does not cover the focused field.

## Decisions

Taken by the owner on 2026-12-25 (D2, D3 item 4 and D8 left to the implementer's choice, recorded here).

| | Question | Decision |
| --- | --- | --- |
| D1 | Where the app lives | This repository (`~/pagepatch`), with `~/pdf_editor` read-only as the reference |
| D2 | PDF object layer and fonts: our own pure-Kotlin code, or PDFBox-Android (depends on `android.graphics`, so `core` tests would need Robolectric; upstream PDFBox's fontbox uses `java.awt.geom`, which Android lacks) | Our own code: `core` stays pure, its tests fast, and its output close to pdf-lib's for byte parity |
| D3 | New dependencies (list below) | Accepted: Gradle resolves them from Google Maven, Maven Central and the Gradle plugin portal, all reachable from the devbox, so nothing is installed by hand. JSON: `kotlinx-serialization-json` |
| D4 | Font set in the APK | The eight families above, four styles each (6.1 MB) |
| D5 | TTL of private copies and recovery data | 7 days after the last change |
| D6 | Milestone order | Viewer (M2) before the edit engine (M3). A file opened from the launcher or `ACTION_VIEW` opens in the viewer; a shared file (`ACTION_SEND`, `ACTION_EDIT`) opens in edit mode, as in the intent table |
| D7 | Viewer renderer | PdfRenderer for pixels; text, links and outline from `core`. No PDFium |
| D8 | Minimum Android version | API 26 (Android 8.0), as Media Cutter and Patchbrush. compileSdk and targetSdk 36 (the platform installed here), JDK 17 |

Dependencies (accepted in D3; versions as in Patchbrush, added in the milestone that first needs them):

1. Android build and UI: Android Gradle plugin, Kotlin, `androidx.activity:activity-compose`, Compose BOM (ui, foundation, material3, material-icons, adaptive), `androidx.lifecycle`, `androidx.core` (FileProvider), `androidx.window`, `androidx.datastore` (recent files).
2. Tests: JUnit 4, Robolectric, Roborazzi, Compose UI test, Espresso accessibility checks.
3. `kotlinx-coroutines` for background work and cancellation.
4. `kotlinx-serialization-json` and its Kotlin compiler plugin, for the op lists, page models and goldens.

Not needed: a WebView, a JS runtime, PDFium, PDFBox, a crypto or zip library.
