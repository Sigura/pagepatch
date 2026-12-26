// Renders fixture pages with the reference pdf.js (as the web editor does: 4 px/pt, no system fonts)
// in headless Chromium and writes golden/renders/<fixture>-p<n>.png.
// Usage: node render.mjs REF OUT fixture.pdf...
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';

const [ref, out, ...files] = process.argv.slice(2);
if (!ref || !out || !files.length) throw new Error('usage: render.mjs REF OUT fixture.pdf...');
// The reference's pnpm store, so the same pdf.js and Playwright versions render as in its tests.
const store = path.join(ref, 'node_modules/.pnpm');
const installed = readdirSync(store);
const pkg = (name) => {
  const dir = installed.filter((d) => d.startsWith(name + '@')).sort().at(-1);
  if (!dir) throw new Error(`${name} is not installed in ${store}`);
  return path.join(store, dir, 'node_modules', name);
};
const pdfjs = pkg('pdfjs-dist');
const { chromium } = await import(path.join(pkg('playwright'), 'index.mjs'));

const PAGE = `<!doctype html><meta charset="utf-8"><script type="module">
import * as pdfjs from '/pdfjs/build/pdf.min.mjs';
pdfjs.GlobalWorkerOptions.workerSrc = '/pdfjs/build/pdf.worker.min.mjs';
window.render = async (name) => {
  const data = new Uint8Array(await (await fetch('/fx/' + name)).arrayBuffer());
  const doc = await pdfjs.getDocument({ data, isEvalSupported: false, useSystemFonts: false, standardFontDataUrl: '/pdfjs/standard_fonts/', cMapUrl: '/pdfjs/cmaps/', cMapPacked: true }).promise;
  const pngs = [];
  for (let n = 1; n <= doc.numPages; n++) {
    const page = await doc.getPage(n);
    const vp = page.getViewport({ scale: 4 });
    const canvas = document.createElement('canvas');
    canvas.width = Math.ceil(vp.width);
    canvas.height = Math.ceil(vp.height);
    await page.render({ canvas, viewport: vp, background: 'white' }).promise;
    pngs.push(canvas.toDataURL('image/png').slice('data:image/png;base64,'.length));
  }
  return pngs;
};
window.ready = true;
</script>`;

const browser = await chromium.launch();
try {
  const page = await browser.newPage();
  await page.route('**/*', (route) => {
    const p = new URL(route.request().url()).pathname;
    if (p === '/') return route.fulfill({ body: PAGE, contentType: 'text/html' });
    if (p.startsWith('/pdfjs/')) return route.fulfill({ body: readFileSync(path.join(pdfjs, p.slice('/pdfjs/'.length))), contentType: p.endsWith('js') ? 'text/javascript' : 'application/octet-stream' });
    if (p.startsWith('/fx/')) return route.fulfill({ body: readFileSync(path.join(out, 'fixtures', path.basename(p))), contentType: 'application/pdf' });
    return route.abort();
  });
  await page.goto('http://golden.local/');
  await page.waitForFunction(() => window.ready);
  for (const f of files) {
    const pngs = await page.evaluate((name) => window.render(name), f);
    pngs.forEach((b64, i) => writeFileSync(path.join(out, 'golden/renders', `${f.replace(/\.pdf$/, '')}-p${i + 1}.png`), Buffer.from(b64, 'base64')));
    console.log(`${f}: ${pngs.length} page(s)`);
  }
} finally {
  await browser.close();
}
