// Form goldens from the reference's pdf.js, run in Node (the reference engine has no form support):
//   golden/forms/forms.fields.json   getFieldObjects of fixtures/forms.pdf
//   golden/forms/filled.pdf          the fixture filled with golden-cases.json's forms.fill through
//                                    annotationStorage and saveDocument
//   golden/forms/filled.fields.json  getFieldObjects of filled.pdf, read back
// Usage: node forms.mjs REF OUT
import { readdirSync, readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const [ref, out] = process.argv.slice(2);
if (!ref || !out) throw new Error('usage: forms.mjs REF OUT');
// saveDocument makes the new file ID from the current time: a fixed clock, as in export.mts, keeps filled.pdf the same on every run.
const FIXED_NOW = Date.UTC(2026, 0, 1);
const RealDate = Date;
globalThis.Date = class extends RealDate {
  constructor(...args) {
    super(...(args.length ? args : [FIXED_NOW]));
  }
  static now() {
    return FIXED_NOW;
  }
};
const store = path.join(ref, 'node_modules/.pnpm');
const dir = readdirSync(store).filter((d) => d.startsWith('pdfjs-dist@')).sort().at(-1);
if (!dir) throw new Error(`pdfjs-dist is not installed in ${store}`);
const pdfjs = await import(path.join(store, dir, 'node_modules', 'pdfjs-dist', 'legacy/build/pdf.mjs'));
const here = path.dirname(new URL(import.meta.url).pathname);
const { forms } = JSON.parse(readFileSync(path.join(here, '..', 'golden-cases.json'), 'utf8'));
const target = path.join(out, 'golden/forms');
mkdirSync(target, { recursive: true });
const json = (v) => JSON.stringify(v, null, 1) + '\n';

const open = (data) => pdfjs.getDocument({ data, isEvalSupported: false, useSystemFonts: false, verbosity: 0 }).promise;

/** getFieldObjects without the parent entries pdf.js adds for the AcroForm tree (no widget, no type). */
async function fields(doc) {
  const all = (await doc.getFieldObjects()) ?? {};
  return Object.fromEntries(Object.entries(all).map(([name, list]) => [name, list.filter((f) => f.type)]).filter(([, list]) => list.length));
}

const original = new Uint8Array(readFileSync(path.join(out, 'fixtures', forms.fixture)));
const doc = await open(original.slice());
const before = await fields(doc);
writeFileSync(path.join(target, 'forms.fields.json'), json(before));

for (const [name, value] of Object.entries(forms.fill)) {
  const widgets = before[name];
  if (!widgets) throw new Error(`No field ${name} in ${forms.fixture}`);
  for (const w of widgets) {
    if (w.type === 'radiobutton') doc.annotationStorage.setValue(w.id, { value: w.exportValues === value });
    else if (w.type === 'checkbox') doc.annotationStorage.setValue(w.id, { value: value === true });
    else if (w.type === 'listbox') doc.annotationStorage.setValue(w.id, { value: [value] });
    else doc.annotationStorage.setValue(w.id, { value });
  }
}
const filled = await doc.saveDocument();
writeFileSync(path.join(target, 'filled.pdf'), filled);
writeFileSync(path.join(target, 'filled.fields.json'), json(await fields(await open(new Uint8Array(filled)))));

// Hybrid XFA: golden/xfa/ holds the fields of xfa-hybrid.pdf, the file filled with golden-cases.json's xfa.fill
// (pdf.js writes the values into the XFA datasets too), its datasets XML, and what pdf.js reports about the XFA of
// both XFA fixtures. Only the ticked radio widget is set: pdf.js writes every saved widget's value to the same
// datasets node, an unticked one as "".
const { xfa } = JSON.parse(readFileSync(path.join(here, '..', 'golden-cases.json'), 'utf8'));
const xfaOut = path.join(out, 'golden/xfa');
mkdirSync(xfaOut, { recursive: true });
const hybrid = await open(new Uint8Array(readFileSync(path.join(out, 'fixtures', xfa.fixture))));
const hybridFields = await fields(hybrid);
writeFileSync(path.join(xfaOut, 'hybrid.fields.json'), json(hybridFields));
for (const [name, value] of Object.entries(xfa.fill)) {
  const widgets = hybridFields[name];
  if (!widgets) throw new Error(`No field ${name} in ${xfa.fixture}`);
  for (const w of widgets) {
    if (w.type === 'radiobutton') {
      if (w.exportValues === value) hybrid.annotationStorage.setValue(w.id, { value: true });
    } else if (w.type === 'checkbox') hybrid.annotationStorage.setValue(w.id, { value: value === true });
    else hybrid.annotationStorage.setValue(w.id, { value });
  }
}
const hybridFilled = await hybrid.saveDocument();
writeFileSync(path.join(xfaOut, 'hybrid-filled.pdf'), hybridFilled);
writeFileSync(path.join(xfaOut, 'hybrid-filled.fields.json'), json(await fields(await open(new Uint8Array(hybridFilled)))));
const { PDFDocument, PDFName, PDFArray, PDFString, decodePDFRawStream } = createRequire(path.join(ref, 'packages/pdf-core/package.json'))('pdf-lib');
const saved = await PDFDocument.load(hybridFilled, { updateMetadata: false });
const parts = saved.catalog.lookup(PDFName.of('AcroForm')).lookup(PDFName.of('XFA'), PDFArray);
const at = parts.asArray().findIndex((o) => o instanceof PDFString && o.decodeText() === 'datasets');
writeFileSync(path.join(xfaOut, 'hybrid-filled.datasets.xml'), Buffer.from(decodePDFRawStream(parts.lookup(at + 1)).decode()).toString('latin1'));

const info = {};
for (const f of [xfa.fixture, xfa.dynamic]) {
  const d = await pdfjs.getDocument({ data: new Uint8Array(readFileSync(path.join(out, 'fixtures', f))), enableXfa: true, isEvalSupported: false, useSystemFonts: false, verbosity: 0 }).promise;
  const meta = (await d.getMetadata()).info;
  info[f] = { isPureXfa: d.isPureXfa, IsAcroFormPresent: meta.IsAcroFormPresent, IsXFAPresent: meta.IsXFAPresent, fields: Object.keys(await fields(d)).length };
}
writeFileSync(path.join(xfaOut, 'formInfo.json'), json(info));
