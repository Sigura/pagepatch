// M13 layout goldens: pdf.js 5.4.624 lays out each dynamic XFA fixture (worker, allXfaHtml) and its XfaLayer renders
// it with pdf_viewer.css in the reference checkout's Playwright Chromium, with the fonts the fixture embeds.
//   golden/xfa-layout/<fixture>.json        per page: size, and every field's and draw's path, box, UI box and value
//   golden/xfa-layout/<case>.datasets.xml   golden-cases.json's xfaLayout cases: the fields filled through the DOM,
//                                           then the datasets of pdf.js's saveDocument
// Boxes are in points from the page's top left (the layer is rendered at scale 1), rounded to 0.01.
// A path names each XFA node by its name and, among same-named nodes under the same parent, its instance index:
// "order[0].rows[0].row[3].qty[0]". A subform split across pages is one instance. Page areas are left out, so a
// draw of the page area (a header) has a top-level path.
// Usage: node xfa-layout.mjs REF OUT
import { readdirSync, readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const [ref, out] = process.argv.slice(2);
if (!ref || !out) throw new Error('usage: xfa-layout.mjs REF OUT');
const store = path.join(ref, 'node_modules/.pnpm');
const latest = (prefix) => readdirSync(store).filter((d) => d.startsWith(prefix)).sort().at(-1) ?? (() => { throw new Error(`${prefix} is not installed in ${store}`); })();
const pdfjsDir = path.join(store, latest('pdfjs-dist@'), 'node_modules/pdfjs-dist');
const { chromium } = createRequire(path.join(store, latest('playwright@'), 'node_modules/playwright/package.json'))('playwright');
const here = path.dirname(new URL(import.meta.url).pathname);
const { xfaLayout } = JSON.parse(readFileSync(path.join(here, '..', 'golden-cases.json'), 'utf8'));
const target = path.join(out, 'golden/xfa-layout');
mkdirSync(target, { recursive: true });
const json = (v) => JSON.stringify(v, null, 1) + '\n';

const browser = await chromium.launch();
let current = null;

// Runs in the page: renders every page's XFA layer, fills `fill` (path → value) through the DOM, and returns the
// items, plus the saved file when there is a fill.
async function inPage({ fill }) {
  const pdfjs = await import('/legacy/build/pdf.mjs');
  pdfjs.GlobalWorkerOptions.workerSrc = '/legacy/build/pdf.worker.mjs';
  const data = new Uint8Array(await (await fetch('/doc.pdf')).arrayBuffer());
  const doc = await pdfjs.getDocument({ data, enableXfa: true, isEvalSupported: false }).promise;
  if (!doc.isPureXfa) throw new Error('not a pure XFA document');
  const round = (v) => Math.round(v * 100) / 100;
  const instances = new Map();
  const paths = new Map();
  const pathOf = (el) => {
    const id = el.getAttribute('data-element-id');
    if (paths.has(id)) return paths.get(id);
    const parent = el.parentElement.closest('[xfaname]:not(.xfaPage)');
    const base = parent ? pathOf(parent) + '.' : '';
    const name = el.getAttribute('xfaname');
    const key = base + name;
    const ids = instances.get(key) ?? [];
    if (!ids.includes(id)) ids.push(id);
    instances.set(key, ids);
    const p = `${key}[${ids.indexOf(id)}]`;
    paths.set(id, p);
    return p;
  };
  const pages = [];
  const holders = [];
  for (let i = 1; i <= doc.numPages; i++) {
    const page = await doc.getPage(i);
    const viewport = page.getViewport({ scale: 1 });
    const holder = document.createElement('div');
    holder.style.cssText = `position:relative;width:${viewport.width}px;height:${viewport.height}px;--scale-factor:1;--user-unit:1;--total-scale-factor:1`;
    const div = document.createElement('div');
    div.className = 'xfaLayer';
    holder.append(div);
    document.body.append(holder);
    pdfjs.XfaLayer.render({ viewport: viewport.clone({ dontFlip: true }), div, xfaHtml: await page.getXfa(), annotationStorage: doc.annotationStorage, linkService: { addLinkAttributes() {} }, intent: 'display' });
    holders.push(holder);
    pages.push({ width: viewport.width, height: viewport.height });
  }
  await document.fonts.ready;
  const named = () => holders.flatMap((h) => [...h.querySelectorAll('[xfaname]')]);
  // Paths in document order first, so instance indices follow it.
  for (const el of named()) pathOf(el);
  const ui = (el) => el.querySelector('input, textarea, select');
  for (const [p, value] of Object.entries(fill ?? {})) {
    const el = named().find((e) => pathOf(e) === p && e.classList.contains('xfaField'));
    if (!el) throw new Error(`no field ${p}`);
    const input = ui(el);
    if (input.type === 'checkbox' || input.type === 'radio') {
      if (input.checked !== value) input.click();
    } else if (input.tagName === 'SELECT') {
      input.selectedIndex = [...input.options].findIndex((o) => o.value === value);
      input.dispatchEvent(new Event('input', { bubbles: true }));
    } else {
      input.value = value;
      input.dispatchEvent(new Event('input', { bubbles: true }));
    }
  }
  holders.forEach((holder, i) => {
    const base = holder.getBoundingClientRect();
    const box = (el) => { const r = el.getBoundingClientRect(); return [r.left - base.left, r.top - base.top, r.width, r.height].map(round); };
    pages[i].items = [...holder.querySelectorAll('.xfaField, .xfaDraw')].map((el) => {
      const item = { kind: el.classList.contains('xfaField') ? 'field' : 'draw', path: el.hasAttribute('xfaname') ? pathOf(el) : null, box: box(el) };
      const input = ui(el);
      // What the binder's setProperty and bindItems change: the caption, the accessible label and a list's options.
      const caption = el.querySelector('.xfaCaption, .xfaCaptionForCheckButton');
      if (caption) item.caption = caption.textContent.replace(/\s+/g, ' ').trim();
      if (input?.hasAttribute('aria-label')) item.label = input.getAttribute('aria-label');
      if (input?.tagName === 'SELECT') item.options = [...input.options].map((o) => [o.textContent, o.value]);
      if (input) {
        item.ui = box(input);
        item.value = input.type === 'checkbox' || input.type === 'radio' ? (input.checked ? input.getAttribute('xfaOn') : input.getAttribute('xfaOff')) : input.value;
      } else {
        item.text = el.textContent.replace(/\s+/g, ' ').trim();
      }
      return item;
    });
  });
  const saved = fill ? Array.from(await doc.saveDocument()) : null;
  return { pages, saved };
}

async function run(fixture, fill) {
  current = readFileSync(path.join(out, 'fixtures', fixture));
  const page = await browser.newPage();
  // saveDocument makes the file ID from the current time: the fixed clock of the other export scripts.
  await page.addInitScript(() => {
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
  });
  const warnings = [];
  page.on('console', (m) => warnings.push(m.text()));
  await page.route('http://ref.test/**', (route) => {
    const p = new URL(route.request().url()).pathname;
    if (p === '/index.html') return route.fulfill({ body: '<!DOCTYPE html><html><head><link rel="stylesheet" href="/web/pdf_viewer.css"></head><body></body></html>', contentType: 'text/html' });
    if (p === '/doc.pdf') return route.fulfill({ body: current, contentType: 'application/pdf' });
    route.fulfill({ body: readFileSync(path.join(pdfjsDir, p)), contentType: p.endsWith('.css') ? 'text/css' : 'text/javascript' });
  });
  await page.goto('http://ref.test/index.html');
  const result = await page.evaluate(inPage, { fill });
  await page.close();
  // A warning means pdf.js left part of the form out: the fixture must change, not the golden.
  if (warnings.some((w) => w.includes('Warning'))) throw new Error(`${fixture}: ${warnings.join('\n')}`);
  return result;
}

const fixtures = readdirSync(path.join(out, 'fixtures')).filter((f) => xfaLayout.fixtures.includes(f)).sort();
if (fixtures.length !== xfaLayout.fixtures.length) throw new Error(`missing XFA fixtures: ${xfaLayout.fixtures.join(', ')}`);
for (const f of fixtures) {
  const { pages } = await run(f, null);
  writeFileSync(path.join(target, f.replace(/\.pdf$/, '.json')), json({ pages }));
  console.log(`${f}: ${pages.length} page(s), ${pages.reduce((n, p) => n + p.items.length, 0)} items`);
}

const { PDFDocument, PDFName, PDFArray, PDFString, decodePDFRawStream } = createRequire(path.join(ref, 'packages/pdf-core/package.json'))('pdf-lib');
for (const c of xfaLayout.fills) {
  const { saved } = await run(c.fixture, c.fill);
  const doc = await PDFDocument.load(new Uint8Array(saved), { updateMetadata: false });
  const parts = doc.catalog.lookup(PDFName.of('AcroForm')).lookup(PDFName.of('XFA'), PDFArray);
  const at = parts.asArray().findIndex((o) => o instanceof PDFString && o.decodeText() === 'datasets');
  writeFileSync(path.join(target, `${c.name}.datasets.xml`), Buffer.from(decodePDFRawStream(parts.lookup(at + 1)).decode()).toString('latin1'));
}
await browser.close();
