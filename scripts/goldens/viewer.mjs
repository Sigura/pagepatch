// Viewer goldens from the reference's pdf.js, run in Node: page labels, outline, links and text items with
// their boxes, written to golden/viewer/<fixture>.json. The text of merged-300.pdf is left out (its pages
// repeat the other fixtures); its labels, outline and links are kept.
// Usage: node viewer.mjs REF OUT
import { readdirSync, readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import path from 'node:path';

const [ref, out] = process.argv.slice(2);
if (!ref || !out) throw new Error('usage: viewer.mjs REF OUT');
const store = path.join(ref, 'node_modules/.pnpm');
const dir = readdirSync(store).filter((d) => d.startsWith('pdfjs-dist@')).sort().at(-1);
if (!dir) throw new Error(`pdfjs-dist is not installed in ${store}`);
const pdfjsDir = path.join(store, dir, 'node_modules', 'pdfjs-dist');
const pdfjs = await import(path.join(pdfjsDir, 'legacy/build/pdf.mjs'));
const version = JSON.parse(readFileSync(path.join(pdfjsDir, 'package.json'), 'utf8')).version;

const fx = path.join(out, 'fixtures');
mkdirSync(path.join(out, 'golden/viewer'), { recursive: true });

async function pageIndexOf(doc, dest) {
  const explicit = typeof dest === 'string' ? await doc.getDestination(dest) : dest;
  if (!Array.isArray(explicit)) return null;
  const target = explicit[0];
  return typeof target === 'number' ? target : doc.getPageIndex(target);
}

async function outline(doc, items) {
  const res = [];
  for (const it of items ?? []) {
    res.push({ title: it.title, pageIndex: it.dest ? await pageIndexOf(doc, it.dest) : null, url: it.url ?? null, items: await outline(doc, it.items) });
  }
  return res;
}

for (const f of readdirSync(fx).filter((f) => f.endsWith('.pdf')).sort()) {
  const data = new Uint8Array(readFileSync(path.join(fx, f)));
  const doc = await pdfjs.getDocument({
    data,
    isEvalSupported: false,
    useSystemFonts: false,
    standardFontDataUrl: path.join(pdfjsDir, 'standard_fonts') + '/',
    cMapUrl: path.join(pdfjsDir, 'cmaps') + '/',
    cMapPacked: true,
    verbosity: 0,
  }).promise;
  const withText = f !== 'merged-300.pdf';
  const pages = [];
  for (let n = 1; n <= doc.numPages; n++) {
    const page = await doc.getPage(n);
    const links = [];
    for (const a of await page.getAnnotations()) {
      if (a.subtype !== 'Link') continue;
      links.push({ rect: a.rect, url: a.url ?? null, pageIndex: a.dest ? await pageIndexOf(doc, a.dest) : null });
    }
    const entry = { pageIndex: n - 1, links };
    if (withText) {
      const tc = await page.getTextContent();
      // `transform` is the text matrix in user space; `width` and `height` are the item's advance and font size.
      entry.text = tc.items.filter((i) => 'str' in i).map((i) => ({ str: i.str, dir: i.dir, transform: i.transform, width: i.width, height: i.height, hasEOL: i.hasEOL }));
    }
    pages.push(entry);
    page.cleanup();
  }
  const result = { pdfjs: version, numPages: doc.numPages, pageLabels: await doc.getPageLabels(), outline: await outline(doc, await doc.getOutline()), pages };
  writeFileSync(path.join(out, 'golden/viewer', f.replace(/\.pdf$/, '.json')), JSON.stringify(result, null, 1) + '\n');
  console.log(`${f}: ${doc.numPages} page(s)`);
  await doc.destroy();
}
