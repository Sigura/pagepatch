// Runs the web editor's pixel algorithms (apps/web/src/editor/rasterGrid.ts) on the pdf.js renders in golden/renders
// and writes their results to golden/pixels/<render>.json, for core's port of them.
// Usage (from the reference checkout, so its packages resolve): tsx pixels.mts REF OUT
import { mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const [ref, out] = process.argv.slice(2);
if (!ref || !out) throw new Error('usage: pixels.mts REF OUT');
const { detectLines, detectSkew, measureLook, pageInkThreshold, scanLayout } = await import(path.join(ref, 'apps/web/src/editor/rasterGrid.ts'));
const pdfLib = createRequire(path.join(ref, 'packages/pdf-core/package.json')).resolve('pdf-lib');
const UPNG = createRequire(pdfLib)('@pdf-lib/upng').default;
const here = path.dirname(new URL(import.meta.url).pathname);
const cases = JSON.parse(readFileSync(path.join(here, '..', 'golden-cases.json'), 'utf8'));

type Rect = { x0: number; y0: number; x1: number; y1: number };
type Pixels = { data: Uint8ClampedArray; width: number; height: number };
const SCALE = 4;

// pdf.js's viewport of an unrotated page at SCALE (as the renders are made) and its Util transforms.
const viewport = (view: Rect) => [SCALE, 0, 0, -SCALE, -SCALE * view.x0, SCALE * view.y1];
const apply = (m: number[], x: number, y: number) => [x * m[0]! + y * m[2]! + m[4]!, x * m[1]! + y * m[3]! + m[5]!];
const applyInverse = (m: number[], x: number, y: number) => {
  const d = m[0]! * m[3]! - m[1]! * m[2]!;
  return [(x * m[3]! - y * m[2]! + m[2]! * m[5]! - m[4]! * m[3]!) / d, (-x * m[1]! + y * m[0]! + m[4]! * m[1]! - m[5]! * m[0]!) / d] as [number, number];
};
const toCss = (m: number[], r: Rect) => {
  const [a, b] = apply(m, r.x0, r.y0) as [number, number];
  const [c, d] = apply(m, r.x1, r.y1) as [number, number];
  return { left: Math.min(a, c), top: Math.min(b, d), width: Math.abs(c - a), height: Math.abs(d - b) };
};

/** `rect` of the page cut from the full render, as background.ts's renderRegion gives it at SCALE px/pt. */
function region(page: Pixels, m: number[], rect: Rect) {
  const css = toCss(m, rect);
  const l = Math.floor(css.left);
  const t = Math.floor(css.top);
  const width = Math.ceil(css.left + css.width) - l;
  const height = Math.ceil(css.top + css.height) - t;
  const data = new Uint8ClampedArray(width * height * 4);
  for (let y = 0; y < height; y++) data.set(page.data.subarray(((t + y) * page.width + l) * 4, ((t + y) * page.width + l + width) * 4), y * width * 4);
  const toPx = (q: Rect): Rect => {
    const c = toCss(m, q);
    return { x0: c.left - l, y0: c.top - t, x1: c.left + c.width - l, y1: c.top + c.height - t };
  };
  return { crop: { l, t, width, height }, region: { img: { data, width, height }, toPage: (x: number, y: number) => applyInverse(m, l + x + 0.5, t + y + 0.5) }, toPx };
}

// The table of the scanned-table fixtures (edit.test.ts), padded as TableSetup.tsx pads it.
const xs = [60, 200, 330, 450, 540];
const ys = [700, 670, 644, 618, 592, 566];
const BORDER = 1.5;

mkdirSync(path.join(out, 'golden/pixels'), { recursive: true });
for (const f of cases.renders as string[]) {
  const name = f.replace(/\.pdf$/, '');
  const view = JSON.parse(readFileSync(path.join(out, 'golden/models', `${name}.json`), 'utf8')).pages[0].view as Rect;
  const m = viewport(view);
  for (const png of readdirSync(path.join(out, 'golden/renders')).filter((p) => p.startsWith(`${name}-p`)).sort()) {
    const img = UPNG.decode(readFileSync(path.join(out, 'golden/renders', png)));
    const page: Pixels = { data: new Uint8ClampedArray(UPNG.toRGBA8(img)[0]), width: img.width, height: img.height };
    const whole = region(page, m, view);
    const result: Record<string, unknown> = {
      threshold: pageInkThreshold(page),
      skew: detectSkew(page),
      layout: scanLayout(whole.region, SCALE),
    };
    if (name.startsWith('scanned-table')) {
      // TableSetup.tsx: the drawn rectangle with 4 pt round it for the borders, then the cells inside their bands.
      const pad = { x0: xs[0]! - 4, y0: ys[5]! - 4, x1: xs[4]! + 4, y1: ys[0]! + 4 };
      const lines = region(page, m, pad);
      const px = lines.toPx(pad);
      const minLen = Math.max(8, (30 * (px.x1 - px.x0)) / (pad.x1 - pad.x0));
      const band = BORDER / 2 + Math.max(1, BORDER / 2);
      const look = region(page, m, { x0: xs[0]! - band, y0: ys[5]! - band, x1: xs[4]! + band, y1: ys[0]! + band });
      const cells = ys.slice(0, -1).map((_, r) => xs.slice(0, -1).map((_, c) => ({ x0: xs[c]! + band, y0: ys[r + 1]! + band, x1: xs[c + 1]! - band, y1: ys[r]! - band })));
      result.lines = { crop: lines.crop, minLen, ...detectLines(lines.region, minLen) };
      result.look = { crop: look.crop, cells, ...measureLook(look.region, look.toPx, cells) };
    }
    writeFileSync(path.join(out, 'golden/pixels', png.replace(/\.png$/, '.json')), JSON.stringify(result, null, 1) + '\n');
    console.log(`${png}: done`);
  }
}
