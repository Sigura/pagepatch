// Tables the reference engine computes from its dependencies, exported for the Kotlin port:
// glyph-name maps and base encodings (fonts/encodings.ts), the standard-14 AFM metrics (@pdf-lib/standard-fonts)
// and fontkit's CFF standard strings and predefined charsets (glyph names of embedded CFF programs).
import { mkdirSync, realpathSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const [ref, out] = process.argv.slice(2);
const pdfCore = path.join(ref, 'packages/pdf-core');
const enc = await import(path.join(pdfCore, 'src/fonts/encodings.ts'));
const requireCore = createRequire(path.join(pdfCore, 'package.json'));
const { Font, FontNames } = requireCore('@pdf-lib/standard-fonts');
// fontkit's exports map hides its files; pdf-core's node_modules link points at the copy it uses.
const fontkitSrc = path.join(realpathSync(path.join(pdfCore, 'node_modules/fontkit')), 'src/cff');
const { default: standardStrings } = await import(path.join(fontkitSrc, 'CFFStandardStrings.js'));
const charsets = await import(path.join(fontkitSrc, 'CFFCharsets.js'));

const dir = path.join(out, 'core/src/main/resources/com/pagepatch/core/data');
mkdirSync(dir, { recursive: true });
const json = (v: unknown) => JSON.stringify(v) + '\n';

writeFileSync(
  path.join(dir, 'encodings.json'),
  json({
    nameToUnicode: [...enc.NAME_TO_UNICODE],
    unicodeToName: [...enc.UNICODE_TO_NAME],
    base: Object.fromEntries(Object.entries(enc.BASE_ENCODINGS as Record<string, (string | undefined)[]>).map(([k, t]) => [k, Array.from(t, (n) => n ?? null)])),
  }),
);

const std14: Record<string, unknown> = {};
for (const name of Object.values(FontNames) as string[]) {
  const f = Font.load(name);
  std14[name] = {
    Ascender: f.Ascender ?? null, Descender: f.Descender ?? null, CapHeight: f.CapHeight ?? null, XHeight: f.XHeight ?? null,
    ItalicAngle: f.ItalicAngle ?? null, StdVW: f.StdVW ?? null, FontBBox: f.FontBBox ?? null, CharWidths: f.CharWidths,
  };
}
writeFileSync(path.join(dir, 'std14.json'), json(std14));
writeFileSync(
  path.join(dir, 'cff.json'),
  json({ standardStrings, ISOAdobe: charsets.ISOAdobeCharset, Expert: charsets.ExpertCharset, ExpertSubset: charsets.ExpertSubsetCharset }),
);
