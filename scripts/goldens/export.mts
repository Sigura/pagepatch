// Runs the TypeScript reference engine of ~/pdf_editor and writes fixtures/ and golden/ under OUT.
// Usage (from the reference checkout, so its node_modules resolve): tsx export.mts REF OUT
import { copyFileSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const [ref, out] = process.argv.slice(2);
if (!ref || !out) throw new Error('usage: export.mts REF OUT');
// Table edits stamp /LastModified with the current time (pieceInfo.ts): a fixed clock keeps the goldens the same on every run.
const FIXED_NOW = Date.UTC(2026, 0, 1);
const RealDate = Date;
globalThis.Date = class extends RealDate {
  constructor(...args: ConstructorParameters<typeof Date>) {
    super(...((args.length ? args : [FIXED_NOW]) as [number]));
  }
  static now() {
    return FIXED_NOW;
  }
} as DateConstructor;
const core = await import(path.join(ref, 'packages/pdf-core/src/index.ts'));
const { analyzePdf, applyEdits, configureFonts, mergePdfs } = core;
const { loadPdf } = await import(path.join(ref, 'packages/pdf-core/src/load.ts'));
const { encryptRc4 } = await import(path.join(ref, 'packages/pdf-core/test/helpers.ts'));
const here = path.dirname(new URL(import.meta.url).pathname);
const cases = JSON.parse(readFileSync(path.join(here, '..', 'golden-cases.json'), 'utf8'));
const repo = path.resolve(here, '..', '..');

const dirs = ['fixtures', 'golden/models', 'golden/edits', 'golden/merges', 'golden/saves', 'golden/renders'].map((d) => path.join(out, d));
for (const d of dirs) mkdirSync(d, { recursive: true });
const fx = path.join(out, 'fixtures');
const json = (v: unknown) => JSON.stringify(v, null, 1) + '\n';
const read = (name: string) => new Uint8Array(readFileSync(path.join(fx, name)));

// The app's font set only (D4), no system fonts: S2 and S3 pick the same faces on every machine.
configureFonts({ dirs: [path.join(repo, 'fonts')], bundled: [], system: false });

console.log('== fixtures');
for (const f of readdirSync(path.join(ref, 'fixtures')).filter((f) => f.endsWith('.pdf')).sort()) copyFileSync(path.join(ref, 'fixtures', f), path.join(fx, f));
const sources: [string, number][] = [['paged-table.pdf', 2], ['cyrillic-subset.pdf', 1], ['zebra-table.pdf', 1], ['latin-standard14.pdf', 2], ['image-table.pdf', 1], ['scanned-table.pdf', 1], ['labelled.pdf', 4], ['simple-truetype.pdf', 1]];
const inputs = [];
for (let i = 0, pages = 0; pages < 300; i++) {
  const [name, count] = sources[i % sources.length]!;
  inputs.push({ file: read(name), name: `${name} #${i + 1}` });
  pages += count;
}
writeFileSync(path.join(fx, 'merged-300.pdf'), await mergePdfs(inputs));
writeFileSync(path.join(fx, 'links.pdf'), await linksFixture());
writeFileSync(path.join(fx, 'forms.pdf'), await formsFixture());
writeFileSync(path.join(fx, 'signature.png'), signaturePng());
writeFileSync(path.join(fx, 'signature.gif'), signatureGif());
writeFileSync(path.join(fx, 'signature.pdf'), await signatureFixture());
writeFileSync(path.join(fx, 'xfa-hybrid.pdf'), await xfaHybridFixture());
writeFileSync(path.join(fx, 'xfa-dynamic.pdf'), await xfaDynamicFixture());
writeFileSync(path.join(fx, 'xfa-position.pdf'), await xfaLayoutFixture(xfaPositionTemplate(Buffer.from(signaturePng()).toString('base64')), xfaData('<form1><page1><fullName>Ada Lovelace</fullName><age>36</age><birthday>1815-12-10</birthday><address/><member>1</member><plan>Family</plan><topics/><contact>2</contact></page1></form1>')));
writeFileSync(path.join(fx, 'xfa-flow.pdf'), await xfaLayoutFixture(xfaFlowTemplate(), xfaFlowData()));
writeFileSync(path.join(fx, 'xfa-table.pdf'), await xfaLayoutFixture(xfaTableTemplate(), xfaTableData()));
writeFileSync(path.join(fx, 'xfa-rich.pdf'), await xfaLayoutFixture(xfaRichTemplate(), xfaData('<letter><reply>I will attend.</reply></letter>')));
writeFileSync(path.join(fx, 'xfa-extras.pdf'), await xfaLayoutFixture(xfaExtrasTemplate(Buffer.from(signaturePng()).toString('base64')), xfaExtrasData()));
writeFileSync(path.join(fx, 'xfa-picture.pdf'), await xfaLayoutFixture(xfaPictureTemplate(), xfaPictureData(), xfaLocaleSet()));
writeFileSync(path.join(fx, 'xfa-breaks.pdf'), await xfaLayoutFixture(xfaBreaksTemplate(), xfaBreaksData()));
writeFileSync(path.join(fx, 'xfa-rotate.pdf'), await xfaLayoutFixture(xfaRotateTemplate(), xfaRotateData()));
// For the viewer's password prompt (user password "secret"). Kept in a subfolder, so the loops over the
// fixtures below, which open files without a password, leave it out.
mkdirSync(path.join(fx, 'encrypted'), { recursive: true });
writeFileSync(path.join(fx, 'encrypted', 'cyrillic-subset.pdf'), await encryptRc4((await loadPdf(read('cyrillic-subset.pdf'))).doc, 'secret', 'owner-secret'));

// Links and outline items of every kind the viewer handles: explicit, named (name tree and old-style /Dests)
// and numbered destinations, URI actions pdf.js keeps or drops, a hidden link, Named and GoToR actions.
async function linksFixture(): Promise<Uint8Array> {
  const { PDFDocument, PDFName, PDFString, PDFHexString, PDFNull, StandardFonts } = createRequire(path.join(ref, 'packages/pdf-core/package.json'))('pdf-lib');
  const doc = await PDFDocument.create({ updateMetadata: false });
  const font = await doc.embedFont(StandardFonts.Helvetica);
  const pages = [1, 2, 3].map((n) => {
    const p = doc.addPage([612, 792]);
    p.drawText(n === 1 ? 'Contents' : `Chapter ${n}`, { x: 72, y: 720, size: 18, font });
    return p;
  });
  const ctx = doc.context;
  const [p1, p2, p3] = pages.map((p) => p.ref);
  const uri = (u: string) => ({ Type: 'Action', S: 'URI', URI: PDFString.of(u) });
  const link = (rect: number[], extra: Record<string, unknown>) => ctx.register(ctx.obj({ Type: 'Annot', Subtype: 'Link', Rect: rect, Border: [0, 0, 0], ...extra }));
  const goTo = (d: unknown) => ({ S: 'GoTo', D: d });
  const annots = [
    link([72, 680, 300, 700], { A: goTo([p3, 'XYZ', 72, 700, PDFNull]) }),
    link([72, 650, 300, 670], { Dest: 'chapter2' }),
    link([72, 620, 300, 640], { Dest: PDFString.of('chapter3') }),
    link([300, 600, 100, 580], { Dest: [1, 'Fit'] }),
    link([72, 550, 300, 570], { A: uri('https://Example.COM:443/a/./b/../c d?q=1 2#top') }),
    link([72, 520, 300, 540], { A: uri('www.example.org/docs') }),
    link([72, 490, 300, 510], { A: uri('mailto:someone@example.com') }),
    link([72, 460, 300, 480], { A: uri('javascript:alert(1)') }),
    link([72, 430, 300, 450], { A: uri('https://example.com/hidden'), F: 32 }),
    link([72, 400, 300, 420], { A: { S: 'Named', N: 'NextPage' } }),
    link([72, 370, 300, 390], { A: { S: 'GoToR', F: PDFString.of('other.pdf'), D: [0, 'Fit'] } }),
  ];
  pages[0]!.node.set(PDFName.of('Annots'), ctx.obj(annots));
  const destsTree = ctx.register(ctx.obj({ Names: [PDFString.of('chapter2'), [p2, 'Fit']] }));
  doc.catalog.set(PDFName.of('Names'), ctx.obj({ Dests: destsTree }));
  doc.catalog.set(PDFName.of('Dests'), ctx.obj({ chapter3: ctx.obj({ D: [p3, 'FitH', 500] }) }));
  doc.catalog.set(PDFName.of('PageLabels'), ctx.obj({ Nums: [0, { S: 'D', St: 5 }] }));
  const outlines = ctx.nextRef();
  const [o1, o2, o21, o3] = [ctx.nextRef(), ctx.nextRef(), ctx.nextRef(), ctx.nextRef()];
  ctx.assign(outlines, ctx.obj({ Type: 'Outlines', First: o1, Last: o3, Count: 4 }));
  ctx.assign(o1, ctx.obj({ Title: PDFString.of('Contents'), Parent: outlines, Next: o2, Dest: [p1, 'Fit'] }));
  ctx.assign(o2, ctx.obj({ Title: PDFHexString.fromText('Глава 2'), Parent: outlines, Prev: o1, Next: o3, First: o21, Last: o21, Count: 1, Dest: 'chapter2', F: 2 }));
  ctx.assign(o21, ctx.obj({ Title: PDFString.of('Website'), Parent: o2, A: uri('https://example.com/') }));
  ctx.assign(o3, ctx.obj({ Title: PDFString.of('Chapter 3'), Parent: outlines, Prev: o2, A: goTo(PDFString.of('chapter3')) }));
  doc.catalog.set(PDFName.of('Outlines'), outlines);
  return doc.save({ useObjectStreams: false });
}

// An AcroForm with every field type the app fills: single-line (required), multi-line, comb, read-only and a
// non-Latin text field, two check boxes, a radio group, an editable combo box and a list box.
async function formsFixture(): Promise<Uint8Array> {
  const req = createRequire(path.join(ref, 'packages/pdf-core/package.json'));
  const { PDFDocument, StandardFonts } = req('pdf-lib');
  const doc = await PDFDocument.create({ updateMetadata: false });
  doc.registerFontkit(req('@pdf-lib/fontkit'));
  const helvetica = await doc.embedFont(StandardFonts.Helvetica);
  const noto = await doc.embedFont(readFileSync(path.join(repo, 'fonts/noto-sans/NotoSans_400Regular.ttf')), { subset: true });
  const page = doc.addPage([595, 842]);
  const form = doc.getForm();
  const at = (label: string, y: number) => {
    page.drawText(label, { x: 60, y: y + 6, size: 11, font: helvetica });
    return { x: 200, y, width: 250, height: 22, font: helvetica };
  };
  const name = form.createTextField('name');
  name.enableRequired();
  name.addToPage(page, at('Name', 760));
  const notes = form.createTextField('notes');
  notes.enableMultiline();
  notes.setText('First line\nSecond line');
  notes.addToPage(page, { ...at('Notes', 680), height: 60 });
  const code = form.createTextField('code');
  code.setMaxLength(6);
  code.enableCombing();
  code.addToPage(page, { ...at('Code', 640), width: 150 });
  const member = form.createTextField('member');
  member.setText('M-1042');
  member.enableReadOnly();
  member.addToPage(page, at('Member', 600));
  const city = form.createTextField('city');
  city.setText('Київ');
  city.addToPage(page, { ...at('City', 560), font: noto });
  city.updateAppearances(noto);
  form.createCheckBox('agree').addToPage(page, { ...at('I agree', 520), width: 16, height: 16 });
  const news = form.createCheckBox('newsletter');
  news.addToPage(page, { ...at('Newsletter', 490), width: 16, height: 16 });
  news.check();
  const size = form.createRadioGroup('size');
  at('Size', 450);
  for (const [i, o] of ['S', 'M', 'L'].entries()) {
    size.addOptionToPage(o, page, { x: 200 + 50 * i, y: 450, width: 16, height: 16 });
    page.drawText(o, { x: 220 + 50 * i, y: 453, size: 11, font: helvetica });
  }
  size.select('M');
  const country = form.createDropdown('country');
  country.addOptions(['France', 'Germany', 'Ukraine']);
  country.enableEditing();
  country.select('Germany');
  country.addToPage(page, at('Country', 410));
  const color = form.createOptionList('color');
  color.addOptions(['Red', 'Green', 'Blue']);
  color.select('Green');
  color.addToPage(page, { ...at('Colour', 320), height: 60 });
  return doc.save({ useObjectStreams: false });
}

// A pen signature scanned to a 240×80 RGBA PNG: dark blue ink, anti-aliased, on a transparent background.
function signaturePng(): Uint8Array {
  const { deflateSync } = createRequire(import.meta.url)('node:zlib');
  const [w, h] = [240, 80];
  const raw = Buffer.alloc((w * 4 + 1) * h);
  const curve = (x: number) => 40 + 22 * Math.sin(x / 19) * Math.cos(x / 53);
  for (let y = 0; y < h; y++) {
    raw[y * (w * 4 + 1)] = 0;
    for (let x = 0; x < w; x++) {
      const slope = (curve(x + 0.5) - curve(x - 0.5));
      const d = Math.abs(y - curve(x)) / Math.sqrt(1 + slope * slope);
      const a = Math.round(255 * Math.min(1, Math.max(0, 2.5 - d)));
      raw.set([20, 40, 120, a], y * (w * 4 + 1) + 1 + x * 4);
    }
  }
  const crcTable = Array.from({ length: 256 }, (_, n) => {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    return c >>> 0;
  });
  const chunk = (type: string, data: Buffer) => {
    const body = Buffer.concat([Buffer.from(type, 'latin1'), data]);
    let c = 0xffffffff;
    for (const b of body) c = crcTable[(c ^ b) & 0xff]! ^ (c >>> 8);
    const len = Buffer.alloc(4);
    len.writeUInt32BE(data.length);
    const crc = Buffer.alloc(4);
    crc.writeUInt32BE((c ^ 0xffffffff) >>> 0);
    return Buffer.concat([len, body, crc]);
  };
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0);
  ihdr.writeUInt32BE(h, 4);
  ihdr.set([8, 6, 0, 0, 0], 8);
  const sig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  return new Uint8Array(Buffer.concat([sig, chunk('IHDR', ihdr), chunk('IDAT', deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]));
}

// The same signature as a GIF89a: one frame, ink where the PNG is at least half opaque, the rest the transparent index.
function signatureGif(): Uint8Array {
  const [w, h] = [240, 80];
  const curve = (x: number) => 40 + 22 * Math.sin(x / 19) * Math.cos(x / 53);
  const px: number[] = [];
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      const slope = curve(x + 0.5) - curve(x - 0.5);
      px.push(Math.abs(y - curve(x)) / Math.sqrt(1 + slope * slope) <= 2 ? 1 : 0);
    }
  }
  // LZW with a 2-bit minimum code size, reset when the table is full.
  const bytes: number[] = [];
  let bitBuf = 0;
  let bitLen = 0;
  const emit = (code: number, size: number) => {
    bitBuf |= code << bitLen;
    bitLen += size;
    while (bitLen >= 8) {
      bytes.push(bitBuf & 0xff);
      bitBuf >>>= 8;
      bitLen -= 8;
    }
  };
  const clear = 4;
  const end = 5;
  let size = 3;
  let table = new Map<string, number>();
  let next = 6;
  emit(clear, size);
  let prefix = String(px[0]);
  for (let i = 1; i < px.length; i++) {
    const k = prefix + ',' + px[i];
    if (table.has(k)) {
      prefix = k;
      continue;
    }
    emit(prefix.includes(',') ? table.get(prefix)! : Number(prefix), size);
    if (next < 4096) {
      table.set(k, next++);
      if (next > 1 << size && size < 12) size++;
    } else {
      emit(clear, size);
      table = new Map();
      next = 6;
      size = 3;
    }
    prefix = String(px[i]);
  }
  emit(prefix.includes(',') ? table.get(prefix)! : Number(prefix), size);
  emit(end, size);
  if (bitLen > 0) bytes.push(bitBuf & 0xff);
  const blocks: number[] = [];
  for (let i = 0; i < bytes.length; i += 255) {
    const chunk = bytes.slice(i, i + 255);
    blocks.push(chunk.length, ...chunk);
  }
  const le = (n: number) => [n & 0xff, n >> 8];
  return new Uint8Array([
    ...Buffer.from('GIF89a', 'latin1'), ...le(w), ...le(h), 0x80, 0, 0,
    255, 255, 255, 20, 40, 120,
    0x21, 0xf9, 4, 0x01, 0, 0, 0, 0,
    0x2c, 0, 0, 0, 0, ...le(w), ...le(h), 0,
    2, ...blocks, 0,
    0x3b,
  ]);
}

// One page with an empty signature field (/FT /Sig, merged with its widget) and a text field beside it.
// pdf-lib can't create signature fields, so the field is built from its low-level objects.
async function signatureFixture(): Promise<Uint8Array> {
  const { PDFDocument, PDFName, PDFString, StandardFonts } = createRequire(path.join(ref, 'packages/pdf-core/package.json'))('pdf-lib');
  const doc = await PDFDocument.create({ updateMetadata: false });
  const helvetica = await doc.embedFont(StandardFonts.Helvetica);
  const page = doc.addPage([595, 842]);
  page.drawText('Agreement', { x: 72, y: 760, size: 18, font: helvetica });
  page.drawText('Signed by the tenant:', { x: 72, y: 400, size: 11, font: helvetica });
  page.drawRectangle({ x: 200, y: 300, width: 240, height: 80, borderWidth: 0.5 });
  const form = doc.getForm();
  const name = form.createTextField('tenant');
  name.setText('Ada Lovelace');
  name.addToPage(page, { x: 200, y: 260, width: 240, height: 22, font: helvetica });
  const ctx = doc.context;
  const sig = ctx.register(ctx.obj({ FT: 'Sig', T: PDFString.of('signature'), Type: 'Annot', Subtype: 'Widget', Rect: [200, 300, 440, 380], F: 4, P: page.ref }));
  page.node.addAnnot(sig);
  form.acroForm.addField(sig);
  return doc.save({ useObjectStreams: false });
}

// Functions, not consts: the fixtures are written above, before a const here would be initialised.
function xfaTemplate(fields: string): string {
  return `<template xmlns="http://www.xfa.org/schema/xfa-template/3.3/">
<subform name="form1" layout="tb" locale="en_US"><pageSet><pageArea name="Page1" id="Page1"><contentArea x="0.25in" y="0.25in" w="8in" h="10.5in"/><medium stock="a4" short="210mm" long="297mm"/></pageArea></pageSet>
<subform name="page1" w="8in" h="10.5in">
${fields}
</subform>
</subform>
</template>
`;
}

/** The XFA array of a form: preamble, template, datasets and postamble streams, as Designer saves them. */
function xfaArray(doc: any, template: string, datasets: string, localeSet?: string) {
  const ctx = doc.context;
  const part = (s: string) => ctx.register(ctx.flateStream(Buffer.from(s, 'utf8')));
  const { PDFString } = createRequire(path.join(ref, 'packages/pdf-core/package.json'))('pdf-lib');
  return ctx.obj([PDFString.of('preamble'), part('<xdp:xdp xmlns:xdp="http://ns.adobe.com/xdp/">\n'), PDFString.of('template'), part(template), PDFString.of('datasets'), part(datasets), ...(localeSet ? [PDFString.of('localeSet'), part(localeSet)] : []), PDFString.of('postamble'), part('</xdp:xdp>\n')]);
}

// A hybrid XFA form: AcroForm fields named as Designer names them, plus the same form in XFA with its data in
// datasets. "email" sits elsewhere in the data than its name says (pdf.js then finds it by its last name part),
// "city" is not filled and has non-ASCII data, "notes" keeps a value with markup characters.
async function xfaHybridFixture(): Promise<Uint8Array> {
  const req = createRequire(path.join(ref, 'packages/pdf-core/package.json'));
  const { PDFDocument, PDFName, StandardFonts } = req('pdf-lib');
  const doc = await PDFDocument.create({ updateMetadata: false });
  const helvetica = await doc.embedFont(StandardFonts.Helvetica);
  const page = doc.addPage([595, 842]);
  const form = doc.getForm();
  const at = (label: string, y: number) => {
    page.drawText(label, { x: 60, y: y + 6, size: 11, font: helvetica });
    return { x: 200, y, width: 250, height: 22, font: helvetica };
  };
  const p = 'form1[0].page1[0].';
  form.createTextField(p + 'name[0]').addToPage(page, at('Name', 760));
  const notes = form.createTextField(p + 'notes[0]');
  notes.enableMultiline();
  notes.setText('Tom & Jerry <cats>');
  notes.addToPage(page, { ...at('Notes', 680), height: 60 });
  const city = form.createTextField(p + 'city[0]');
  city.setText('Café');
  city.addToPage(page, at('City', 640));
  form.createTextField(p + 'email[0]').addToPage(page, at('Email', 600));
  form.createCheckBox(p + 'agree[0]').addToPage(page, { ...at('I agree', 560), width: 16, height: 16 });
  const size = form.createRadioGroup(p + 'size[0]');
  at('Size', 520);
  for (const [i, o] of ['S', 'M', 'L'].entries()) {
    size.addOptionToPage(o, page, { x: 200 + 50 * i, y: 520, width: 16, height: 16 });
    page.drawText(o, { x: 220 + 50 * i, y: 523, size: 11, font: helvetica });
  }
  const country = form.createDropdown(p + 'country[0]');
  country.addOptions(['France', 'Germany', 'Ukraine']);
  country.select('France');
  country.addToPage(page, at('Country', 480));
  const field = (name: string, ui: string) => `<field name="${name}" w="3in" h="9mm"><ui>${ui}</ui></field>`;
  const template = xfaTemplate([
    field('name', '<textEdit/>'),
    field('notes', '<textEdit multiLine="1"/>'),
    field('city', '<textEdit/>'),
    field('email', '<textEdit/>'),
    field('agree', '<checkButton/>').replace('</ui>', '</ui><items><text>Yes</text><text>Off</text></items>'),
    `<exclGroup name="size">${['S', 'M', 'L'].map((o, i) => `<field name="${o}"><ui><checkButton shape="round"/></ui><items><text>${i}</text></items></field>`).join('')}</exclGroup>`,
    field('country', '<choiceList open="onEntry"/>').replace('</ui>', '</ui><items><text>France</text><text>Germany</text><text>Ukraine</text></items>'),
  ].join('\n'));
  const datasets = `<xfa:datasets xmlns:xfa="http://www.xfa.org/schema/xfa-data/1.0/">
<xfa:data>
<form1>
 <page1>
  <name/>
  <notes>Tom &amp; Jerry &lt;cats&gt;</notes>
  <city>Café</city>
  <agree>Off</agree>
  <size/>
  <country>France</country>
 </page1>
 <contact>
  <email/>
 </contact>
</form1>
</xfa:data>
</xfa:datasets>
`;
  // Appearances first: updateFieldAppearances goes through getForm, which drops the XFA entry.
  form.updateFieldAppearances();
  form.acroForm.dict.set(PDFName.of('XFA'), xfaArray(doc, template, datasets));
  return doc.save({ useObjectStreams: false, updateFieldAppearances: false });
}

// A dynamic XFA form: the AcroForm has no fields, the form lives only in the XFA template. Readers without XFA
// show the page's fallback text.
async function xfaDynamicFixture(): Promise<Uint8Array> {
  const req = createRequire(path.join(ref, 'packages/pdf-core/package.json'));
  const { PDFDocument, PDFName, StandardFonts } = req('pdf-lib');
  const doc = await PDFDocument.create({ updateMetadata: false });
  const helvetica = await doc.embedFont(StandardFonts.Helvetica);
  const page = doc.addPage([595, 842]);
  page.drawText('Please wait...', { x: 72, y: 760, size: 18, font: helvetica });
  page.drawText('This form needs a viewer that supports XFA forms.', { x: 72, y: 730, size: 11, font: helvetica });
  const ctx = doc.context;
  const template = xfaTemplate('<field name="name" w="3in" h="9mm"><ui><textEdit/></ui></field>').replace('<subform name="form1"', '<subform name="form1" restoreState="auto"');
  const datasets = '<xfa:datasets xmlns:xfa="http://www.xfa.org/schema/xfa-data/1.0/"><xfa:data><form1><page1><name/></page1></form1></xfa:data></xfa:datasets>\n';
  const acroForm = ctx.obj({ Fields: [] });
  acroForm.set(PDFName.of('XFA'), xfaArray(doc, template, datasets));
  doc.catalog.set(PDFName.of('AcroForm'), ctx.register(acroForm));
  doc.catalog.set(PDFName.of('NeedsRendering'), ctx.obj(true));
  return doc.save({ useObjectStreams: false });
}

// M13 layout fixtures: dynamic XFA forms (no AcroForm fields, /NeedsRendering) with Latin subsets of the bundled
// Arimo and Noto Serif in /DR. pdf.js lays an XFA form out with the fonts it finds there by /FontFamily.
async function xfaLayoutFixture(template: string, datasets: string, localeSet?: string): Promise<Uint8Array> {
  const req = createRequire(path.join(ref, 'packages/pdf-core/package.json'));
  const { PDFDocument, PDFName, StandardFonts } = req('pdf-lib');
  const doc = await PDFDocument.create({ updateMetadata: false });
  const helvetica = await doc.embedFont(StandardFonts.Helvetica);
  const page = doc.addPage([595, 842]);
  page.drawText('Please wait...', { x: 72, y: 760, size: 18, font: helvetica });
  page.drawText('This form needs a viewer that supports XFA forms.', { x: 72, y: 730, size: 11, font: helvetica });
  const ctx = doc.context;
  const dr = ctx.obj({});
  const faces: [string, string, number, number][] = [
    ['arimo/Arimo_400Regular.ttf', 'Arimo', 400, 0],
    ['arimo/Arimo_700Bold.ttf', 'Arimo', 700, 0],
    ['noto-serif/NotoSerif_400Regular.ttf', 'Noto Serif', 400, 0],
    ['noto-serif/NotoSerif_700Bold.ttf', 'Noto Serif', 700, 0],
    ['noto-serif/NotoSerif_400Regular_Italic.ttf', 'Noto Serif', 400, -12],
  ];
  for (const [i, [file, family, weight, angle]] of faces.entries()) {
    dr.set(PDFName.of(`F${i}`), await simpleTrueType(doc, readFileSync(path.join(repo, 'fonts', file)), family, weight, angle));
  }
  const acroForm = ctx.obj({ Fields: [] });
  acroForm.set(PDFName.of('DR'), ctx.obj({ Font: dr }));
  acroForm.set(PDFName.of('XFA'), xfaArray(doc, template, datasets, localeSet));
  doc.catalog.set(PDFName.of('AcroForm'), ctx.register(acroForm));
  doc.catalog.set(PDFName.of('NeedsRendering'), ctx.obj(true));
  return doc.save({ useObjectStreams: false });
}

// A simple TrueType font (WinAnsi, codes 32-126) as Designer embeds them: pdf.js's XFA font loader skips composite
// fonts, and keeps an XFA font's own cmap and OS/2 tables. fontkit's subset has neither, so a (3,1) format 4 cmap of
// the codes is added, with the original's OS/2 and name tables and a version 3 post table (no glyph names).
async function simpleTrueType(doc: any, bytes: Uint8Array, family: string, weight: number, italicAngle: number) {
  const req = createRequire(path.join(ref, 'packages/pdf-core/package.json'));
  const { PDFName, PDFString } = req('pdf-lib');
  const fk = req('@pdf-lib/fontkit').create(Buffer.from(bytes));
  const subset = fk.createSubset();
  const codes = Array.from({ length: 95 }, (_, i) => 32 + i);
  const gids = codes.map((c) => subset.includeGlyph(fk.glyphForCodePoint(c)));
  const parts: Uint8Array[] = [];
  await new Promise((resolve) => subset.encodeStream().on('data', (b: Uint8Array) => parts.push(b)).on('end', resolve));
  const ttf = withCmap(Buffer.concat(parts), Buffer.from(bytes), codes, gids);
  const scale = 1000 / fk.unitsPerEm;
  const ctx = doc.context;
  const name = `${family.replace(/ /g, '')}-${weight === 700 ? 'Bold' : italicAngle ? 'Italic' : 'Regular'}`;
  const descriptor = ctx.obj({
    Type: 'FontDescriptor', FontName: name, Flags: 32 + (italicAngle ? 64 : 0),
    FontBBox: [fk.bbox.minX, fk.bbox.minY, fk.bbox.maxX, fk.bbox.maxY].map((v: number) => Math.round(v * scale)),
    ItalicAngle: italicAngle, Ascent: Math.round(fk.ascent * scale), Descent: Math.round(fk.descent * scale),
    CapHeight: Math.round(fk.capHeight * scale), StemV: weight === 700 ? 120 : 80, FontWeight: weight,
    FontFile2: ctx.register(ctx.flateStream(ttf)),
  });
  descriptor.set(PDFName.of('FontFamily'), PDFString.of(family));
  return ctx.register(ctx.obj({
    Type: 'Font', Subtype: 'TrueType', BaseFont: name, FirstChar: 32, LastChar: 126, Encoding: 'WinAnsiEncoding',
    Widths: codes.map((c) => Math.round(fk.glyphForCodePoint(c).advanceWidth * scale)), FontDescriptor: ctx.register(descriptor),
  }));
}

/** The sfnt with a cmap table added (one format 4 segment per code, then the 0xFFFF end segment) and tables of the original. */
function withCmap(sfnt: Buffer, original: Buffer, codes: number[], gids: number[]): Buffer {
  const segs = codes.length + 1;
  const sub = Buffer.alloc(16 + segs * 8);
  sub.writeUInt16BE(4, 0);
  sub.writeUInt16BE(sub.length, 2);
  sub.writeUInt16BE(segs * 2, 6);
  const pow = 2 ** Math.floor(Math.log2(segs));
  sub.writeUInt16BE(pow * 2, 8);
  sub.writeUInt16BE(Math.log2(pow), 10);
  sub.writeUInt16BE(segs * 2 - pow * 2, 12);
  const ends = 14, starts = 16 + segs * 2, deltas = starts + segs * 2, offsets = deltas + segs * 2;
  [...codes, 0xffff].forEach((c, i) => {
    sub.writeUInt16BE(c, ends + i * 2);
    sub.writeUInt16BE(c, starts + i * 2);
    sub.writeUInt16BE(i < codes.length ? (gids[i]! - c + 0x10000) & 0xffff : 1, deltas + i * 2);
    sub.writeUInt16BE(0, offsets + i * 2);
  });
  const cmap = Buffer.concat([Buffer.from([0, 0, 0, 1, 0, 3, 0, 1, 0, 0, 0, 12]), sub]);
  const read = (font: Buffer) => Array.from({ length: font.readUInt16BE(4) }, (_, i) => {
    const at = 12 + i * 16;
    return { tag: font.toString('latin1', at, at + 4), data: font.subarray(font.readUInt32BE(at + 8), font.readUInt32BE(at + 8) + font.readUInt32BE(at + 12)) };
  });
  const own = read(original);
  const post = Buffer.from(own.find((t) => t.tag === 'post')!.data.subarray(0, 32));
  post.writeUInt32BE(0x00030000, 0);
  const tables = read(sfnt).filter((t) => !['cmap', 'OS/2', 'name', 'post'].includes(t.tag));
  tables.push({ tag: 'cmap', data: cmap }, { tag: 'post', data: post }, ...own.filter((t) => t.tag === 'OS/2' || t.tag === 'name'));
  tables.sort((a, b) => (a.tag < b.tag ? -1 : 1));
  const n = tables.length;
  const head = Buffer.alloc(12 + n * 16);
  sfnt.copy(head, 0, 0, 4);
  const pow2 = 2 ** Math.floor(Math.log2(n));
  head.writeUInt16BE(n, 4);
  head.writeUInt16BE(pow2 * 16, 6);
  head.writeUInt16BE(Math.log2(pow2), 8);
  head.writeUInt16BE(n * 16 - pow2 * 16, 10);
  const body: Buffer[] = [];
  let offset = head.length;
  tables.forEach((t, i) => {
    const padded = Buffer.concat([t.data, Buffer.alloc((4 - (t.data.length % 4)) % 4)]);
    let sum = 0;
    for (let j = 0; j < padded.length; j += 4) sum = (sum + padded.readUInt32BE(j)) >>> 0;
    head.write(t.tag, 12 + i * 16, 'latin1');
    head.writeUInt32BE(sum, 12 + i * 16 + 4);
    head.writeUInt32BE(offset, 12 + i * 16 + 8);
    head.writeUInt32BE(t.data.length, 12 + i * 16 + 12);
    body.push(padded);
    offset += padded.length;
  });
  return Buffer.concat([head, ...body]);
}

function xfaDoc(body: string): string {
  return `<template xmlns="http://www.xfa.org/schema/xfa-template/3.3/">\n${body}\n</template>\n`;
}

function xfaData(body: string): string {
  return `<xfa:datasets xmlns:xfa="http://www.xfa.org/schema/xfa-data/1.0/"><xfa:data>${body}</xfa:data></xfa:datasets>\n`;
}

function a4Page(name: string, x: string, y: string, w: string, h: string, extra = ''): string {
  return `<pageArea name="${name}" id="${name}"><contentArea x="${x}" y="${y}" w="${w}" h="${h}"/><medium stock="a4" short="210mm" long="297mm"/>${extra}</pageArea>`;
}

function xfaFont(size: number, weight = 'normal', typeface = 'Arimo'): string {
  return `<font typeface="${typeface}" size="${size}pt" weight="${weight}"/>`;
}

// Every field type and draw kind in a positioned page: captions left and top, borders and fills, a line, a
// rectangle, the signature PNG as an image, and values from the data. Three scripts, which pdf.js doesn't run: a
// FormCalc validate on the age, a FormCalc initialize event that sets the address and a JavaScript click event on
// the button.
function xfaPositionTemplate(png: string): string {
  const caption = (text: string, placement = 'left', reserve = '25mm') =>
    `<caption placement="${placement}" reserve="${reserve}">${xfaFont(9)}<value><text>${text}</text></value><para vAlign="middle"/></caption>`;
  const box = '<border><edge stroke="solid" thickness="0.5pt"><color value="0,0,0"/></edge><fill><color value="240,244,255"/></fill></border>';
  const field = (name: string, x: string, y: string, w: string, h: string, ui: string, cap: string, more = '') =>
    `<field name="${name}" x="${x}" y="${y}" w="${w}" h="${h}">${xfaFont(10)}<margin topInset="1mm" bottomInset="1mm" leftInset="1mm" rightInset="1mm"/><para vAlign="middle"/><ui>${ui}</ui>${cap}${more}</field>`;
  return xfaDoc(`<subform name="form1" layout="tb" locale="en_US">
<pageSet>${a4Page('Page1', '15mm', '15mm', '180mm', '267mm')}</pageSet>
<subform name="page1" layout="position" w="180mm" h="267mm">
<draw name="title" x="0mm" y="0mm" w="180mm" h="10mm">${xfaFont(16, 'bold')}<value><text>Membership application</text></value><para hAlign="center"/></draw>
<draw name="rule" x="0mm" y="12mm" w="180mm" h="0mm"><value><line><edge thickness="1pt"/></line></value></draw>
<draw name="frame" x="0mm" y="16mm" w="180mm" h="120mm"><value><rectangle><edge thickness="0.5pt"><color value="128,128,128"/></edge><corner radius="3mm"/><fill><color value="250,250,250"/></fill></rectangle></value></draw>
${field('fullName', '5mm', '20mm', '110mm', '9mm', `<textEdit>${box}</textEdit>`, caption('Full name'))}
${field('age', '120mm', '20mm', '55mm', '9mm', `<numericEdit>${box}</numericEdit>`, caption('Age', 'left', '12mm'), '<validate scriptTest="error"><script>$ &gt;= 18</script></validate>')}
${field('birthday', '5mm', '32mm', '80mm', '9mm', `<dateTimeEdit>${box}</dateTimeEdit>`, caption('Born'))}
${field('address', '5mm', '44mm', '170mm', '24mm', `<textEdit multiLine="1">${box}</textEdit>`, caption('Address', 'top', '5mm'), '<event activity="initialize" name="event__initialize"><script contentType="application/x-formcalc">$ = "Not given yet"</script></event>')}
${field('member', '5mm', '72mm', '60mm', '7mm', '<checkButton shape="square" size="4mm"/>', caption('Existing member', 'right', '45mm'), '<items><integer>1</integer><integer>0</integer></items>')}
${field('plan', '5mm', '82mm', '90mm', '9mm', `<choiceList open="onEntry">${box}</choiceList>`, caption('Plan'), '<items><text>Basic</text><text>Family</text><text>Student</text></items>')}
${field('topics', '100mm', '82mm', '75mm', '24mm', `<choiceList open="always" commitOn="exit">${box}</choiceList>`, caption('Topics', 'top', '5mm'), '<items><text>History</text><text>Science</text><text>Music</text></items>')}
<exclGroup name="contact" x="5mm" y="94mm" w="90mm" h="8mm" layout="lr-tb">
${['Email', 'Phone', 'Post'].map((o, i) => `<field name="${o.toLowerCase()}" w="30mm" h="8mm">${xfaFont(9)}<ui><checkButton shape="round" size="3.5mm"/></ui>${caption(o, 'right', '20mm')}<items><integer>${i + 1}</integer></items></field>`).join('')}
</exclGroup>
<field name="send" x="140mm" y="125mm" w="35mm" h="8mm">${xfaFont(10, 'bold')}<ui><button/></ui><border><edge thickness="0.5pt"/><fill><color value="210,220,240"/></fill></border><caption><value><text>Send</text></value><para hAlign="center" vAlign="middle"/></caption><event activity="click" name="event__click"><script contentType="application/x-javascript">xfa.host.messageBox("Thank you");</script></event></field>
<draw name="logo" x="5mm" y="110mm" w="60mm" h="20mm"><value><image contentType="image/png" aspect="fit">${png}</image></value></draw>
<draw name="note" x="70mm" y="110mm" w="65mm" h="12mm">${xfaFont(8)}<value><text>Signed applications are kept for five years.</text></value></draw>
</subform>
</subform>`);
}

// A tb flow over three pages: a header on every page, then one "row" subform per data row (25), each a lr-tb
// line of fields, and a total at the end, with a FormCalc calculate script. Every field has a data node: pdf.js
// saves no value for a field without one.
function xfaFlowTemplate(): string {
  const cell = (name: string, w: string, ui = '<textEdit/>') =>
    `<field name="${name}" w="${w}" h="9mm">${xfaFont(10)}<margin leftInset="1mm" rightInset="1mm"/><para vAlign="middle"/><ui>${ui}</ui><border><edge thickness="0.5pt"><color value="160,160,160"/></edge></border></field>`;
  return xfaDoc(`<subform name="order" layout="tb" locale="en_US">
<pageSet>${a4Page('Sheet', '20mm', '30mm', '170mm', '110mm', `<draw name="header" x="20mm" y="12mm" w="170mm" h="10mm">${xfaFont(14, 'bold')}<value><text>Order sheet</text></value></draw>`)}</pageSet>
<draw name="intro" w="170mm" minH="8mm">${xfaFont(10)}<value><text>One line per item. Quantities are whole units.</text></value></draw>
<subform name="rows" layout="tb" w="170mm">
<subform name="row" layout="lr-tb" w="170mm"><occur min="0" max="-1"/><bind match="dataRef" ref="$.row[*]"/>
${cell('item', '100mm')}${cell('qty', '30mm', '<numericEdit/>')}${cell('ok', '20mm', '<checkButton size="4mm"/>').replace('</field>', '<items><integer>1</integer><integer>0</integer></items></field>')}
</subform>
</subform>
<field name="total" w="80mm" h="9mm">${xfaFont(10, 'bold')}<ui><numericEdit/></ui><caption reserve="30mm"><value><text>Total</text></value></caption><calculate><script>Sum(rows.row[*].qty)</script></calculate></field>
</subform>`);
}

function xfaFlowData(): string {
  const rows = Array.from({ length: 25 }, (_, i) => `<row><item>Item ${i + 1}</item><qty>${(i * 7) % 12 + 1}</qty><ok>${i % 3 === 0 ? 1 : 0}</ok></row>`).join('');
  return xfaData(`<order><rows>${rows}</rows><total>182</total></order>`);
}

// A table subform with column widths, a header row, data rows and a cell that spans two columns.
function xfaTableTemplate(): string {
  const cell = (text: string, weight = 'normal', span = 1) =>
    `<draw w="10mm" h="8mm" colSpan="${span}">${xfaFont(10, weight)}<margin leftInset="1.5mm"/><para vAlign="middle"/><border><edge thickness="0.5pt"/></border><value><text>${text}</text></value></draw>`;
  const field = (name: string) => `<field name="${name}" h="8mm">${xfaFont(10)}<margin leftInset="1.5mm"/><para vAlign="middle"/><ui><textEdit/></ui><border><edge thickness="0.5pt"/></border></field>`;
  const row = (name: string, cells: string) => `<subform name="${name}" layout="row">${cells}</subform>`;
  return xfaDoc(`<subform name="sheet" layout="tb" locale="en_US">
<pageSet>${a4Page('Page1', '20mm', '20mm', '170mm', '257mm')}</pageSet>
<draw name="caption" w="170mm" h="10mm">${xfaFont(14, 'bold')}<value><text>Opening hours</text></value></draw>
<subform name="hours" layout="table" columnWidths="40mm 45mm 45mm 40mm">
${row('head', cell('Day', 'bold') + cell('Opens', 'bold') + cell('Closes', 'bold') + cell('Note', 'bold'))}
${['Monday', 'Tuesday', 'Wednesday'].map((d, i) => row(`day${i}`, cell(d) + field('opens') + field('closes') + field('note'))).join('\n')}
${row('weekend', cell('Weekend') + cell('Closed all day', 'normal', 2) + field('note'))}
</subform>
</subform>`);
}

function xfaTableData(): string {
  return xfaData(`<sheet><hours><day0><opens>09:00</opens><closes>18:00</closes><note/></day0><day1><opens>09:00</opens><closes>20:00</closes><note>Late</note></day1><day2><opens>10:00</opens><closes>18:00</closes><note/></day2><weekend><note>Call ahead</note></weekend></hours></sheet>`);
}

// XHTML rich text in Noto Serif and Arimo: bold, italic, sizes, alignment, a paragraph that wraps and a draw that
// grows to fit its text. Bold and italic are spans with styles, as Designer writes them: pdf.js's <b> and <i> call a
// TextMeasure method that doesn't exist, and its layout stops.
function xfaRichTemplate(): string {
  const xhtml = (body: string) => `<exData contentType="text/html"><body xmlns="http://www.w3.org/1999/xhtml" xmlns:xfa="http://www.xfa.org/schema/xfa-data/1.0/">${body}</body></exData>`;
  return xfaDoc(`<subform name="letter" layout="tb" locale="en_US">
<pageSet>${a4Page('Page1', '25mm', '25mm', '160mm', '247mm')}</pageSet>
<draw name="heading" w="160mm" minH="10mm"><value>${xhtml('<p style="font-family:\'Noto Serif\';font-size:18pt;font-weight:bold;text-align:center">Notice of meeting</p>')}</value></draw>
<draw name="body" w="160mm" minH="10mm"><value>${xhtml('<p style="font-family:\'Noto Serif\';font-size:11pt">The annual meeting takes place on <span style="font-weight:bold">12 March</span> in the <span style="font-style:italic">main hall</span>. Members who cannot attend may send a written vote, which the secretary must receive no later than one week before the meeting.</p><p style="font-family:Arimo;font-size:9pt;text-align:right">Secretary, <span style="font-weight:bold">M. Jones</span></p>')}</value></draw>
<draw name="plain" w="160mm" minH="6mm">${xfaFont(10, 'normal', 'Noto Serif')}<para hAlign="justify" spaceAbove="4mm"/><value><text>Plain text in Noto Serif, justified across the full width of the column so that the second line shows where it wraps.</text></value></draw>
<field name="reply" w="160mm" minH="20mm">${xfaFont(10)}<ui><textEdit multiLine="1"><border><edge thickness="0.5pt"/></border></textEdit></ui><caption placement="top" reserve="6mm">${xfaFont(10, 'bold')}<value><text>Your reply</text></value></caption><value><text>I will attend.</text></value></field>
</subform>`);
}

// M15's drawing and binding: arcs (a full circle and a part), a rounded rectangle with a coloured border and fill,
// coloured text, a button, an image field with its image, a signature field; setProperty (a caption's text, a
// tooltip and a para attribute from the data) and bindItems (a choice list's items from the data).
function xfaExtrasTemplate(png: string): string {
  const caption = (text: string, reserve = '25mm') =>
    `<caption placement="left" reserve="${reserve}">${xfaFont(9)}<value><text>${text}</text></value><para vAlign="middle"/></caption>`;
  const box = '<border><edge stroke="solid" thickness="0.5pt"><color value="0,0,0"/></edge></border>';
  return xfaDoc(`<subform name="extras" layout="tb" locale="en_US">
<pageSet>${a4Page('Page1', '15mm', '15mm', '180mm', '267mm')}</pageSet>
<subform name="page1" layout="position" w="180mm" h="267mm">
<draw name="heading" x="0mm" y="0mm" w="180mm" h="10mm"><font typeface="Arimo" size="14pt" weight="bold"><fill><color value="0,70,140"/></fill></font><value><text>Drawing and binding</text></value></draw>
<draw name="circle" x="0mm" y="14mm" w="30mm" h="30mm"><value><arc><edge thickness="1pt"><color value="200,0,0"/></edge><fill><color value="255,230,230"/></fill></arc></value></draw>
<draw name="quarter" x="35mm" y="14mm" w="30mm" h="30mm"><value><arc startAngle="0" sweepAngle="90"><edge thickness="1.5pt"><color value="0,120,0"/></edge></arc></value></draw>
<draw name="card" x="70mm" y="14mm" w="60mm" h="30mm"><value><rectangle><edge thickness="1pt"><color value="0,0,160"/></edge><corner radius="5mm"/><fill><color value="230,240,255"/></fill></rectangle></value></draw>
<draw name="warning" x="135mm" y="14mm" w="45mm" h="30mm"><font typeface="Arimo" size="10pt"><fill><color value="180,0,0"/></fill></font><border><edge thickness="1pt"><color value="180,0,0"/></edge><fill><color value="255,250,220"/></fill></border><margin topInset="2mm" leftInset="2mm" rightInset="2mm" bottomInset="2mm"/><value><text>Red text in a red frame on a yellow fill.</text></value></draw>
<field name="member" x="0mm" y="50mm" w="110mm" h="9mm">${xfaFont(10)}<para hAlign="left" vAlign="middle"/><ui><textEdit>${box}</textEdit></ui>${caption('Name')}<assist><toolTip>Name</toolTip></assist>
<setProperty target="caption.value.text" ref="$data.extras.labels.member"/><setProperty target="assist.toolTip" ref="$data.extras.labels.memberTip"/><setProperty target="para.hAlign" ref="$data.extras.labels.align"/></field>
<field name="plan" x="0mm" y="62mm" w="110mm" h="9mm">${xfaFont(10)}<para vAlign="middle"/><ui><choiceList open="onEntry">${box}</choiceList></ui>${caption('Plan')}<items><text>Placeholder</text></items>
<bindItems ref="$data.extras.plans.plan[*]" labelRef="label" valueRef="code"/></field>
<field name="photo" x="0mm" y="76mm" w="60mm" h="40mm"><ui><imageEdit data="embed"/></ui><border><edge thickness="0.5pt"><color value="100,100,100"/></edge></border><value><image contentType="image/png" aspect="fit">${png}</image></value></field>
<field name="signHere" x="70mm" y="76mm" w="80mm" h="20mm"><ui><signature/></ui><border><edge thickness="0.5pt"/></border>${caption('Signature', '20mm')}</field>
<field name="submit" x="70mm" y="104mm" w="40mm" h="10mm">${xfaFont(10, 'bold')}<ui><button/></ui><border><edge thickness="0.5pt"><color value="0,0,120"/></edge><fill><color value="200,215,245"/></fill></border><caption><value><text>Submit</text></value><para hAlign="center" vAlign="middle"/></caption></field>
</subform>
</subform>`);
}

function xfaExtrasData(): string {
  return xfaData('<extras><labels><member>Member name</member><memberTip>As on the membership card</memberTip><align>right</align></labels><plans><plan><label>Basic</label><code>B</code></plan><plan><label>Family</label><code>F</code></plan><plan><label>Student</label><code>S</code></plan></plans><page1><member>Ada Lovelace</member><plan>F</plan></page1></extras>');
}

// M16's picture clauses: display (format), edit (ui), data (bind) and validate pictures of every category, a picture
// with alternatives, zero{}, a date picture of the locale (date.long{}), a field in a locale of the form's localeSet
// (nl_NL) and FormCalc date functions in two calculates, one reading a formattedValue. pdf.js ignores pictures and
// scripts: it shows the values as the data has them.
function xfaPictureTemplate(): string {
  const box = '<border><edge stroke="solid" thickness="0.5pt"><color value="0,0,0"/></edge></border>';
  let y = 12;
  const field = (name: string, label: string, ui: string, more = '', attrs = '') => {
    const f = `<field name="${name}" x="0mm" y="${y}mm" w="130mm" h="9mm"${attrs}>${xfaFont(10)}<margin topInset="1mm" bottomInset="1mm" leftInset="1mm" rightInset="1mm"/><para vAlign="middle"/><ui>${ui}</ui><caption placement="left" reserve="40mm">${xfaFont(9)}<value><text>${label}</text></value><para vAlign="middle"/></caption>${more}</field>`;
    y += 11;
    return f;
  };
  const edit = (kind: string, picture = '') => `<${kind}>${box}</${kind}>${picture && `<picture>${picture}</picture>`}`;
  const format = (picture: string) => `<format><picture>${picture}</picture></format>`;
  const calc = (script: string) => `<calculate><script contentType="application/x-formcalc">${script}</script></calculate>`;
  return xfaDoc(`<subform name="pictures" layout="tb" locale="en_US">
<pageSet>${a4Page('Page1', '15mm', '15mm', '180mm', '267mm')}</pageSet>
<subform name="page1" layout="position" w="180mm" h="267mm">
<draw name="heading" x="0mm" y="0mm" w="180mm" h="10mm">${xfaFont(14, 'bold')}<value><text>Formats from picture clauses</text></value></draw>
${field('start', 'Start', edit('dateTimeEdit', 'date{MM/DD/YYYY}'), format('date{MMMM D, YYYY}'))}
${field('due', 'Due', edit('dateTimeEdit', 'date{YYYY-MM-DD}'), format('date{EEE, D MMM YYYY}') + '<bind match="once"><picture>date{DD.MM.YYYY}</picture></bind>')}
${field('days', 'Days', edit('numericEdit'), calc('Date2Num(due.formattedValue, "EEE, D MMM YYYY") - Date2Num(start, "YYYY-MM-DD")'))}
${field('weekLater', 'A week later', edit('textEdit'), calc('Num2Date(Date2Num(start, "YYYY-MM-DD") + 7, "D MMMM YYYY")'))}
${field('meeting', 'Meeting', edit('dateTimeEdit', 'time{HH:MM}'), format('time{h:MM A}'))}
${field('amount', 'Amount', edit('numericEdit', 'num{zzzz9.zz}'), format('num{$z,zz9.99}'))}
${field('fee', 'Fee', edit('numericEdit'), format("num{$z,zz9.99}|zero{'free'}"))}
${field('phone', 'Phone', edit('textEdit'), format('text{(999) 999-9999}'))}
${field('postcode', 'Postcode', edit('textEdit'), '<validate formatTest="error"><picture>text{9999}</picture><message><text name="formatTest">Enter four digits.</text></message></validate>')}
${field('either', 'Either date', edit('dateTimeEdit', 'date{DD/MM/YYYY}|date{YYYY-MM-DD}'), format('date{DD/MM/YYYY}'))}
${field('nlDate', 'Datum', edit('dateTimeEdit'), format('date{EEEE D MMMM YYYY}'), ' locale="nl_NL"')}
${field('nlAmount', 'Bedrag', edit('numericEdit'), format('num{z,zzz,zz9.99}'), ' locale="nl_NL"')}
${field('firstDay', 'First day', edit('dateTimeEdit'), format('date.long{}') + '<value><text>2026-01-01</text></value>')}
</subform>
</subform>`);
}

function xfaPictureData(): string {
  return xfaData('<pictures><page1><start>2026-03-05</start><due>15.04.2026</due><days/><weekLater/><meeting>14:30:00</meeting><amount>1234.5</amount><fee>0</fee><phone>5551234567</phone><postcode>1011</postcode><either>2026-07-04</either><nlDate>2026-12-27</nlDate><nlAmount>1234567.891</nlAmount></page1></pictures>');
}

// The localeSet packet Designer writes for the locales a form uses.
function xfaLocaleSet(): string {
  const list = (tag: string, items: string[], abbr = false) => `<${tag}Names${abbr ? ' abbr="1"' : ''}>${items.map((i) => `<${tag}>${i}</${tag}>`).join('')}</${tag}Names>`;
  const named = (tag: string, items: [string, string][]) => items.map(([n, v]) => `<${tag} name="${n}">${v}</${tag}>`).join('');
  const locale = (name: string, desc: string, l: { months: string[]; monthsAbbr: string[]; days: string[]; daysAbbr: string[]; eras: string[]; date: string[]; time: string[]; num: string[]; symbols: string[]; currency: string[] }) =>
    `<locale name="${name}" desc="${desc}"><calendarSymbols name="gregorian">${list('month', l.months)}${list('month', l.monthsAbbr, true)}${list('day', l.days)}${list('day', l.daysAbbr, true)}${list('meridiem', ['AM', 'PM'])}${list('era', l.eras)}</calendarSymbols>`
    + `<datePatterns>${named('datePattern', [['full', l.date[0]!], ['long', l.date[1]!], ['med', l.date[2]!], ['short', l.date[3]!]])}</datePatterns>`
    + `<timePatterns>${named('timePattern', [['full', l.time[0]!], ['long', l.time[1]!], ['med', l.time[2]!], ['short', l.time[3]!]])}</timePatterns>`
    + '<dateTimeSymbols>GyMdkHmsSEDFwWahKzZ</dateTimeSymbols>'
    + `<numberPatterns>${named('numberPattern', [['numeric', l.num[0]!], ['currency', l.num[1]!], ['percent', l.num[2]!]])}</numberPatterns>`
    + `<numberSymbols>${named('numberSymbol', [['decimal', l.symbols[0]!], ['grouping', l.symbols[1]!], ['percent', '%'], ['minus', '-'], ['zero', '0']])}</numberSymbols>`
    + `<currencySymbols>${named('currencySymbol', [['symbol', l.currency[0]!], ['isoname', l.currency[1]!], ['decimal', l.symbols[0]!]])}</currencySymbols></locale>`;
  return `<localeSet xmlns="http://www.xfa.org/schema/xfa-locale-set/2.7/">${locale('en_US', 'English (United States)', {
    months: ['January', 'February', 'March', 'April', 'May', 'June', 'July', 'August', 'September', 'October', 'November', 'December'],
    monthsAbbr: ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'],
    days: ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'],
    daysAbbr: ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'],
    eras: ['BC', 'AD'],
    date: ['EEEE, MMMM D, YYYY', 'MMMM D, YYYY', 'MMM D, YYYY', 'M/D/YY'],
    time: ['h:MM:SS A Z', 'h:MM:SS A Z', 'h:MM:SS A', 'h:MM A'],
    num: ['z,zzz,zzz,zz9.zzz', '$z,zzz,zzz,zz9.99|($z,zzz,zzz,zz9.99)', 'z,zzz,zzz,zz9%'],
    symbols: ['.', ','],
    currency: ['$', 'USD'],
  })}${locale('nl_NL', 'Dutch (Netherlands)', {
    months: ['januari', 'februari', 'maart', 'april', 'mei', 'juni', 'juli', 'augustus', 'september', 'oktober', 'november', 'december'],
    monthsAbbr: ['jan', 'feb', 'mrt', 'apr', 'mei', 'jun', 'jul', 'aug', 'sep', 'okt', 'nov', 'dec'],
    days: ['zondag', 'maandag', 'dinsdag', 'woensdag', 'donderdag', 'vrijdag', 'zaterdag'],
    daysAbbr: ['zo', 'ma', 'di', 'wo', 'do', 'vr', 'za'],
    eras: ['v. Chr.', 'n. Chr.'],
    date: ['EEEE D MMMM YYYY', 'D MMMM YYYY', 'D MMM YYYY', 'DD-MM-YY'],
    time: ["HH:MM:SS' uur' Z", 'HH:MM:SS Z', 'HH:MM:SS', 'HH:MM'],
    num: ['z,zzz,zzz,zz9.zzz', '$ z,zzz,zzz,zz9.99', 'z,zzz,zzz,zz9%'],
    symbols: [',', '.'],
    currency: ['\u20ac', 'EUR'],
  })}</localeSet>\n`;
}

// M17's flow controls: a table longer than a page that repeats its header row (overflow leader) and ends each page
// with a trailer, a keep-intact block in a subformSet, an area of positioned items, a breakBefore to a page area of
// two columns named by its id, and a break element that moves on to the next content area.
function xfaBreaksTemplate(): string {
  const box = '<border><edge stroke="solid" thickness="0.5pt"><color value="0,0,0"/></edge></border>';
  const text = (name: string, w: string, h: string, value: string, more = '') =>
    `<draw name="${name}" w="${w}" h="${h}">${xfaFont(10)}<value><text>${value}</text></value>${more}</draw>`;
  const cell = (name: string, w: string) => `<field name="${name}" w="${w}" h="7mm">${xfaFont(9)}<ui><textEdit>${box}</textEdit></ui></field>`;
  const para = 'Each appendix block is a fixed-height text that flows down the left column and then the right one.';
  return xfaDoc(`<subform name="report" layout="tb" locale="en_US">
<pageSet>
${a4Page('Page1', '15mm', '20mm', '180mm', '257mm', `<draw name="running" x="15mm" y="8mm" w="180mm" h="8mm">${xfaFont(9)}<value><text>Quarterly report</text></value></draw>`)}
<pageArea name="Wide" id="Wide"><contentArea name="left" id="left" x="15mm" y="20mm" w="85mm" h="257mm"/><contentArea name="right" id="right" x="110mm" y="20mm" w="85mm" h="257mm"/><medium stock="a4" short="210mm" long="297mm"/><draw name="wideHeader" x="15mm" y="8mm" w="180mm" h="8mm">${xfaFont(9)}<value><text>Appendix</text></value></draw></pageArea>
</pageSet>
<subform name="intro" layout="tb" w="180mm">
${text('title', '180mm', '10mm', 'Sales by item', '<para hAlign="center"/>')}
<subform name="summaryBox" layout="position" w="180mm" h="24mm">
<area name="totals" x="5mm" y="3mm">
<draw name="totalLabel" x="0mm" y="0mm" w="40mm" h="8mm">${xfaFont(10)}<value><text>Total</text></value></draw>
<field name="revenue" x="45mm" y="0mm" w="60mm" h="8mm">${xfaFont(10)}<ui><textEdit>${box}</textEdit></ui></field>
<draw name="totalNote" x="0mm" y="10mm" w="120mm" h="8mm">${xfaFont(8)}<value><text>Totals sit in an area: their places are relative to it.</text></value></draw>
</area>
</subform>
</subform>
<subform name="table" layout="tb" w="180mm">
<overflow leader="headerRow" trailer="continued"/>
<subform name="headerRow" layout="lr-tb" w="180mm" h="7mm">${text('itemHead', '120mm', '7mm', 'Item')}${text('amountHead', '60mm', '7mm', 'Amount')}</subform>
<subform name="line" layout="lr-tb" w="180mm" h="7mm"><occur min="1" max="-1"/>${cell('item', '120mm')}${cell('amount', '60mm')}</subform>
<subform name="continued" layout="position" w="180mm" h="6mm"><draw name="continuedText" x="0mm" y="0mm" w="180mm" h="6mm">${xfaFont(8, 'normal', 'Noto Serif')}<value><text>(continued)</text></value></draw></subform>
</subform>
<subformSet name="signOffSet" relation="ordered">
<subform name="signOff" layout="tb" w="180mm"><keep intact="contentArea"/>
${text('signLabel', '180mm', '8mm', 'Signed off by')}
<field name="signedBy" w="90mm" h="8mm">${xfaFont(10)}<ui><textEdit>${box}</textEdit></ui></field>
</subform>
</subformSet>
<subform name="appendix" layout="tb" w="85mm">
<breakBefore targetType="pageArea" target="#Wide" startNew="1"/>
${[1, 2, 3, 4, 5, 6].map((i) => text(`block${i}`, '85mm', '55mm', `${i}. ${para}`)).join('\n')}
</subform>
<subform name="closing" layout="tb" w="85mm">
<break before="contentArea" startNew="1"/>
${text('closingText', '85mm', '20mm', 'Closing notes start a content area of their own.')}
</subform>
</subform>`);
}

function xfaBreaksData(): string {
  const lines = Array.from({ length: 40 }, (_, i) => `<line><item>Item ${i + 1}</item><amount>${(i + 1) * 5}</amount></line>`).join('');
  return xfaData(`<report><intro><summaryBox><revenue>4100</revenue></summaryBox></intro><table>${lines}</table><signOffSet><signOff><signedBy>Ada Lovelace</signedBy></signOff></signOffSet></report>`);
}

// Turned and anchored items in a positioned subform: draws and fields at 90, 180 and 270 degrees, the nine anchor
// points, a turned and anchored field, and an anchored subform with a field inside.
function xfaRotateTemplate(): string {
  const box = '<border><edge stroke="solid" thickness="0.5pt"><color value="0,0,0"/></edge></border>';
  const label = (name: string, x: string, y: string, w: string, h: string, more: string, value: string) =>
    `<draw name="${name}" x="${x}" y="${y}" w="${w}" h="${h}" ${more}>${xfaFont(9)}<value><text>${value}</text></value>${box}</draw>`;
  const field = (name: string, x: string, y: string, w: string, h: string, more: string) =>
    `<field name="${name}" x="${x}" y="${y}" w="${w}" h="${h}" ${more}>${xfaFont(10)}<ui><textEdit>${box}</textEdit></ui></field>`;
  const anchors = ['topLeft', 'topCenter', 'topRight', 'middleLeft', 'middleCenter', 'middleRight', 'bottomLeft', 'bottomCenter', 'bottomRight'];
  return xfaDoc(`<subform name="turned" layout="tb" locale="en_US">
<pageSet>
${a4Page('Page1', '15mm', '15mm', '180mm', '267mm', `<draw name="spine" x="8mm" y="200mm" w="60mm" h="6mm" rotate="90">${xfaFont(8)}<value><text>Spine label</text></value></draw>`)}
</pageSet>
<subform name="page1" layout="position" w="180mm" h="260mm">
${label('r0', '10mm', '10mm', '50mm', '10mm', '', 'Not turned')}
${label('r90', '80mm', '70mm', '50mm', '10mm', 'rotate="90"', 'Turned 90')}
${label('r180', '150mm', '30mm', '50mm', '10mm', 'rotate="180"', 'Turned 180')}
${label('r270', '160mm', '20mm', '50mm', '10mm', 'rotate="270"', 'Turned 270')}
${anchors.map((a, i) => label(`a_${a}`, `${30 + (i % 3) * 55}mm`, `${100 + Math.floor(i / 3) * 20}mm`, '40mm', '8mm', `anchorType="${a}"`, a)).join('\n')}
${field('code', '20mm', '230mm', '60mm', '9mm', 'rotate="90"')}
${field('note', '120mm', '200mm', '60mm', '9mm', 'anchorType="bottomRight" rotate="180"')}
<subform name="stamp" layout="tb" x="140mm" y="240mm" w="50mm" anchorType="middleCenter">
${field('stampedBy', '0mm', '0mm', '50mm', '9mm', '')}
</subform>
</subform>
</subform>`);
}

function xfaRotateData(): string {
  return xfaData('<turned><page1><code>XK-42</code><note>Upside down</note><stamp><stampedBy>Ada</stampedBy></stamp></page1></turned>');
}

console.log('== page models');
for (const f of readdirSync(fx).filter((f) => f.endsWith('.pdf')).sort()) {
  const a = await analyzePdf(read(f));
  writeFileSync(path.join(out, 'golden/models', f.replace(/\.pdf$/, '.json')), json({ pageCount: a.pageCount, pages: a.pages }));
}

// "$box:<page>:<index>" and "$table:<page>:<index>" name elements of the fixture's model.
function resolve(ops: unknown[], pages: { textBoxes: { id: string }[]; tables: { id: string }[] }[]): unknown[] {
  return JSON.parse(JSON.stringify(ops), (_k, v) => {
    const m = typeof v === 'string' ? /^\$(box|table):(\d+):(\d+)$/.exec(v) : null;
    if (!m) return v;
    const list = m[1] === 'box' ? pages[Number(m[2])]?.textBoxes : pages[Number(m[2])]?.tables;
    const el = list?.[Number(m[3])];
    if (!el) throw new Error(`No element ${v}`);
    return el.id;
  });
}

console.log('== edits');
for (const c of cases.edits) {
  const original = read(c.fixture);
  const ops = resolve(c.ops, (await analyzePdf(original)).pages);
  const r = await applyEdits(original, ops);
  writeFileSync(path.join(out, 'golden/edits', `${c.name}.pdf`), r.bytes);
  writeFileSync(path.join(out, 'golden/edits', `${c.name}.json`), json({ fixture: c.fixture, ops, reports: r.reports, warnings: r.warnings, overflows: r.overflows, continuations: r.continuations, pages: r.pages }));
}

console.log('== merges');
for (const m of cases.merges) {
  const bytes = await mergePdfs(m.inputs.map((i: { file: string; pages?: string }) => ({ file: read(i.file), ...(i.pages && { pages: i.pages }) })));
  writeFileSync(path.join(out, 'golden/merges', `${m.name}.pdf`), bytes);
  const a = await analyzePdf(bytes);
  writeFileSync(path.join(out, 'golden/merges', `${m.name}.json`), json({ inputs: m.inputs, pageCount: a.pageCount, pages: a.pages }));
}

// The full writer: every fixture saved untouched (pdf-lib, classic xref), and RC4-encrypted copies of a few
// (the reference's test helper) with the decrypted copy analyzePdf returns for them.
console.log('== saves');
for (const f of readdirSync(fx).filter((f) => f.endsWith('.pdf')).sort()) {
  const { doc } = await loadPdf(read(f));
  writeFileSync(path.join(out, 'golden/saves', f), await doc.save({ useObjectStreams: false }));
}
for (const f of cases.encrypted) {
  const { doc } = await loadPdf(read(f));
  const enc = await encryptRc4(doc, 'user-pw', 'owner-pw');
  const name = f.replace(/\.pdf$/, '');
  writeFileSync(path.join(out, 'golden/saves', `${name}.rc4.pdf`), enc);
  writeFileSync(path.join(out, 'golden/saves', `${name}.rc4-decrypted.pdf`), (await analyzePdf(enc, { password: 'owner-pw' })).decryptedBytes);
}
