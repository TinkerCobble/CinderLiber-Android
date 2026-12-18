import { BlobReader, TextWriter, ZipReader } from './engine/vendor/zip.js';

function getXML(value) {
  const doc = new DOMParser().parseFromString(value, 'application/xml');
  if (doc.querySelector('parsererror')) throw new Error('This document is invalid.');
  return doc;
}

function extractOdt(value, doc) {
  const xml = getXML(value);
  const body = [...xml.getElementsByTagNameNS('*', 'text')].find(el => el.parentElement?.localName === 'body');
  if (!body) throw new Error('No text was found in this OpenDocument file.');
  for (const source of body.getElementsByTagName('*')) {
    if (!['h', 'p'].includes(source.localName)) continue;
    const heading = Number(source.getAttributeNS('urn:oasis:names:tc:opendocument:xmlns:text:1.0', 'outline-level'));
    const line = doc.createElement(source.localName === 'h' ? 'h' + Math.max(1, Math.min(6, heading || 1)) : 'p');
    line.textContent = source.textContent;
    doc.body.append(line);
  }
}

function appendPlain(text, doc) {
  for (const paragraph of text.split(/\r?\n\s*\r?\n/)) {
    const line = doc.createElement('p');
    line.textContent = paragraph;
    line.style.whiteSpace = 'pre-wrap';
    doc.body.append(line);
  }
}

function rtfText(text) {
  if (!text.startsWith('{\\rtf')) throw new Error('This RTF file is invalid.');
  const ignored = new Set(['fonttbl','colortbl','stylesheet','info','pict','object','header','footer','listtable','listoverridetable']);
  const token = /\\([a-z]+)(-?\d+)? ?|\\'([\da-f]{2})|\\([^a-zA-Z])|[{}]|[^{}\\]+/gi;
  const singleByte = new TextDecoder('windows-1252');
  const states = [{ skip: false, uc: 1 }];
  let result = '', fallback = 0;
  for (const match of text.matchAll(token)) {
    const raw = match[0], state = states.at(-1);
    if (raw === '{') states.push({ ...state });
    else if (raw === '}') { if (states.length > 1) states.pop(); }
    else if (match[1]) {
      const word = match[1], number = Number(match[2]);
      if (ignored.has(word)) state.skip = true;
      if (state.skip) continue;
      if (word === 'par' || word === 'line') result += '\n';
      else if (word === 'tab') result += '\t';
      else if (word === 'uc' && Number.isFinite(number)) state.uc = Math.max(0, Math.min(8, number));
      else if (word === 'u' && Number.isFinite(number)) {
        result += String.fromCharCode(number & 65535);
        fallback = state.uc;
      }
    } else if (match[4] === '*') state.skip = true;
    else if (!state.skip) {
      const value = match[3] ? singleByte.decode(Uint8Array.of(parseInt(match[3], 16)))
        : match[4] || raw.replace(/[\r\n]/g, '');
      result += value.slice(fallback);
      fallback = Math.max(0, fallback - value.length);
    }
  }
  return result;
}

function safeDocument(html) {
  const doc = new DOMParser().parseFromString(html, 'text/html');
  for (const element of doc.querySelectorAll('script,iframe,frame,object,embed,link,base,form,meta[http-equiv]')) element.remove();
  for (const element of doc.querySelectorAll('*')) {
    for (const { name, value } of Array.from(element.attributes)) {
      if (name.startsWith('on') || ((name === 'href' || name === 'src') && /^\s*javascript:/i.test(value))) element.removeAttribute(name);
    }
  }
  return doc;
}

export async function openDocument(file, format, title) {
  let doc = document.implementation.createHTMLDocument(title);
  if (format === 'docx') {
    await import('./converters/mammoth.js');
    const parsed = await globalThis.mammoth.convertToHtml({ arrayBuffer: await file.arrayBuffer() });
    doc = safeDocument(parsed.value);
  } else if (format === 'odt') {
    const zip = new ZipReader(new BlobReader(file));
    try {
      const entry = (await zip.getEntries()).find(item => item.filename === 'content.xml' && !item.directory);
      if (!entry || entry.uncompressedSize > 32 * 1024 * 1024) throw new Error('OpenDocument content is missing or too large.');
      extractOdt(await entry.getData(new TextWriter()), doc);
    } finally { await zip.close(); }
  } else if (format === 'md') {
    await import('./converters/markdown-it.js');
    doc = safeDocument(globalThis.markdownit({ html: false }).render(await file.text()));
  } else if (format === 'rtf') appendPlain(rtfText(await file.text()), doc);
  else appendPlain(await file.text(), doc);

  const headings = [...doc.querySelectorAll('h1,h2,h3,h4,h5,h6')];
  const toc = headings.map((header, index) => {
    if (!header.id) header.id = 'heading-' + index;
    return { label: header.textContent, href: '#' + header.id };
  });
  if (!toc.length) toc.push({ label: title, href: 'document' });
  const source = '<!doctype html>' + doc.documentElement.outerHTML;
  const href = URL.createObjectURL(new Blob([source], { type: 'text/html' }));
  const anchor = id => d => d.getElementById(id);
  return {
    metadata: { title },
    toc,
    sections: [{ id: 'document', size: source.length, load: () => href, createDocument: () => safeDocument(source) }],
    resolveHref: link => ({ index: 0, anchor: link.startsWith('#') ? anchor(link.slice(1)) : () => null }),
    splitTOCHref: link => ['document', link.startsWith('#') ? link.slice(1) : null],
    getTOCFragment: (d, id) => d.getElementById(id),
    isExternal: link => /^[\w+.-]+:/i.test(link),
    destroy: () => URL.revokeObjectURL(href),
  };
}
