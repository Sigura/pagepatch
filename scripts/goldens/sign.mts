// M12 goldens: visual signatures and flattening done with pdf-lib 1.17.1 on a document loaded by the reference's
// loadPdf and saved by its incremental writer, as the Kotlin port does them.
//   golden/signatures/<name>.pdf   golden-cases.json's signatures[name].ops applied to its fixture
// Usage (from the reference checkout, so its node_modules resolve): tsx sign.mts REF OUT
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const [ref, out] = process.argv.slice(2);
if (!ref || !out) throw new Error('usage: sign.mts REF OUT');
const { loadPdf } = await import(path.join(ref, 'packages/pdf-core/src/load.ts'));
const { snapshotObjects, writeIncremental } = await import(path.join(ref, 'packages/pdf-core/src/save/incremental.ts'));
const lib = createRequire(path.join(ref, 'packages/pdf-core/package.json'))('pdf-lib');
const { PDFName, PDFArray, PDFRef, LineCapStyle, LineJoinStyle, degrees } = lib;
const here = path.dirname(new URL(import.meta.url).pathname);
const { signatures } = JSON.parse(readFileSync(path.join(here, '..', 'golden-cases.json'), 'utf8'));
const target = path.join(out, 'golden/signatures');
mkdirSync(target, { recursive: true });

type Ink = { width: number; height: number; lineWidth: number; color: [number, number, number]; strokes: number[][] };
type Op = { type: string; id?: string; field?: string; pageIndex?: number; rect?: { x0: number; y0: number; x1: number; y1: number }; ink?: Ink; image?: { format: string; data: string } };

/** "$file:<path>" names a file under OUT; the op carries its bytes as base64. */
const bytesOf = (data: string) => (data.startsWith('$file:') ? new Uint8Array(readFileSync(path.join(out, data.slice(6)))) : new Uint8Array(Buffer.from(data, 'base64')));

/** Strokes of the drawing pad (y down, `width` × `height`) mapped into a box at (x, y) of `w` × `h` points. */
function inkOperators(ink: Ink, x: number, y: number, w: number, h: number) {
  const ops = [
    lib.pushGraphicsState(),
    lib.setStrokingRgbColor(...ink.color),
    lib.concatTransformationMatrix(w / ink.width, 0, 0, -h / ink.height, x, y + h),
    lib.setLineWidth(ink.lineWidth),
    lib.setLineCap(LineCapStyle.Round),
    lib.setLineJoin(LineJoinStyle.Round),
  ];
  for (const s of ink.strokes) {
    ops.push(lib.moveTo(s[0], s[1]));
    // A single point is a dot: a zero-length line with round caps.
    if (s.length === 2) ops.push(lib.lineTo(s[0], s[1]));
    for (let i = 2; i < s.length; i += 2) ops.push(lib.lineTo(s[i], s[i + 1]));
  }
  ops.push(lib.stroke(), lib.popGraphicsState());
  return ops;
}

async function embed(doc: any, image: { format: string; data: string }) {
  const b = bytesOf(image.data);
  return image.format === 'png' ? doc.embedPng(b) : doc.embedJpg(b);
}

/** The terminal field named `name`, merged with its widget or with widget kids: the first widget gets the appearance. */
function widgetOf(doc: any, name: string) {
  const field = doc.getForm().getFields().find((f: any) => f.getName() === name);
  if (!field) throw new Error(`No field ${name}`);
  return field.acroField.getWidgets()[0];
}

async function placeSignature(doc: any, op: Op) {
  const ctx = doc.context;
  if (op.field !== undefined) {
    const widget = widgetOf(doc, op.field);
    const { width: w, height: h } = widget.getRectangle();
    const [cw, ch] = op.ink ? [op.ink.width, op.ink.height] : [0, 0];
    let ap;
    if (op.image) {
      const img = await embed(doc, op.image);
      // Fitted into the field, keeping its aspect ratio, centred.
      const s = Math.min(w / img.width, h / img.height);
      const dw = img.width * s;
      const dh = img.height * s;
      const ops = lib.drawImage('Image', { x: (w - dw) / 2, y: (h - dh) / 2, width: dw, height: dh, rotate: degrees(0), xSkew: degrees(0), ySkew: degrees(0) });
      ap = ctx.formXObject(ops, { BBox: [0, 0, w, h], Resources: { XObject: { Image: img.ref } } });
    } else {
      const s = Math.min(w / cw, h / ch);
      const dw = cw * s;
      const dh = ch * s;
      ap = ctx.formXObject(inkOperators(op.ink!, (w - dw) / 2, (h - dh) / 2, dw, dh), { BBox: [0, 0, w, h] });
    }
    widget.dict.set(PDFName.of('AP'), ctx.obj({ N: ctx.register(ap) }));
    return;
  }
  const page = doc.getPage(op.pageIndex!);
  const { x0, y0, x1, y1 } = op.rect!;
  if (op.image) page.drawImage(await embed(doc, op.image), { x: x0, y: y0, width: x1 - x0, height: y1 - y0 });
  else page.pushOperators(...inkOperators(op.ink!, x0, y0, x1 - x0, y1 - y0));
}

/**
 * pdf-lib's flatten without regenerating appearances (the app's fills already wrote them), and with one fix:
 * removeField deletes the widget kids of a field but leaves them in the page's /Annots, where the incremental
 * update would keep them, so they are taken out of /Annots too.
 */
function flatten(doc: any) {
  const kids = new Set<unknown>();
  for (const f of doc.getForm().getFields()) {
    const k = f.acroField.dict.lookup(PDFName.of('Kids'));
    if (k instanceof PDFArray) for (const r of k.asArray()) if (r instanceof PDFRef) kids.add(r);
  }
  doc.getForm().flatten({ updateFieldAppearances: false });
  for (const page of doc.getPages()) {
    const annots = page.node.Annots();
    if (!annots) continue;
    for (let i = annots.size() - 1; i >= 0; i--) if (kids.has(annots.get(i))) annots.remove(i);
  }
}

for (const c of signatures) {
  const original = new Uint8Array(readFileSync(path.join(out, c.fixture)));
  const { doc } = await loadPdf(original);
  const snapshot = snapshotObjects(doc.context);
  // Like the Kotlin apply: the last op for a signature id wins, signatures go in first, the flattening last.
  const last = new Map<string, Op>();
  for (const op of c.ops as Op[]) if (op.type === 'placeSignature') last.set(op.id!, op);
  for (const op of c.ops as Op[]) if (op.type === 'placeSignature' && last.get(op.id!) === op) await placeSignature(doc, op);
  if ((c.ops as Op[]).some((op) => op.type === 'flattenForm')) flatten(doc);
  await doc.flush();
  writeFileSync(path.join(target, `${c.name}.pdf`), writeIncremental(original, doc.context, snapshot));
}
