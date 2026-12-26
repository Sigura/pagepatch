# Architecture

```
core   Pure Kotlin, tested on the JVM. PDF objects, parser and writer, filters, crypto,
       content streams, fonts (sfnt, CFF, Type1), page models, table detection, edits,
       incremental save, merge and arrange, XFA layout and FormCalc, pixel algorithms
       on IntArray pixels.
app    Compose UI and Android I/O: launcher, viewer, editor, Merge & Pages, intents,
       file copies, saving, sharing, recent files, recovery, printing, crash screen.
       Page pixels come from Android's PdfRenderer.
```

`core` reaches fonts only through `FontSource` and decodes images only through `ImageDecoder`; `app` and the JVM tests provide them. `core` never depends on `app`.

## The reference

The engine is a Kotlin port of the TypeScript `pdf-core` in `~/pdf_editor` (read-only), which stays the reference. `scripts/export-goldens.sh` runs it on the fixtures and writes `golden/`:

- page models, which the port must match as JSON;
- edit output, which must be byte-identical where no font is embedded;
- XFA layouts from pdf.js, matched within 0.5 pt.

The object layer follows pdf-lib 1.17.1, and JavaScript number formatting is copied wherever output depends on it. Details are in `docs/STATUS.md` under "Decisions taken while working".

## Edits and saving

Every edit is one op in a list. The whole list is applied again to the original bytes, as the web server does, and Save writes the result as an incremental update (or a full rewrite when pages were rearranged). The private copy and the op list are the recovery data.

## Packages in app

| Package | What it holds |
| --- | --- |
| `launcher` | Start screen, recent list, password and licences dialogs |
| `viewer` | Viewer screen and state, rendering, find and selection |
| `editor` | Edit mode: text, tables, forms, signatures |
| `merge` | Merge & Pages |
| `document` | Intents, file access, opening, workspaces |
| `recent` | Recent files and thumbnails |
| `fonts` | Bundled, system and added fonts for core's `FontSource` |
| `render` | PdfRenderer wrapper and bitmap image decoder |
| `print` | Print adapter |
| `crash` | Crash handler, crash screen, PDF renderer guard |
