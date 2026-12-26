import { makeBook } from './engine/view.js';
import { FootnoteHandler } from './engine/footnotes.js';
import { Overlayer } from './engine/overlayer.js';
import { openDocument } from './documents.js';

const documents = new Set(['txt', 'md', 'docx', 'odt', 'rtf']);
const themes = {
  paper: ['#fcf8ef', '#272c24'],
  white: ['#ffffff', '#232721'],
  sepia: ['#ecdcb9', '#352b20'],
  night: ['#181f1c', '#e3eadf'],
  oled: ['#000000', '#e5e5e5'],
};
export const defaultPrefs = {
  theme: 'paper', size: 19, family: 'serif', spacing: 1.65, margin: 22, flow: 'scroll',
  speech: 100, align: 'original', columns: 'auto', paper: '', text: '',
  hideChrome: true, keepAwake: false, pdfMode: 'page', zoom: 'fit-width',
};
export const palette = { amber: '#efbc41', green: '#7cb985', rose: '#e188a0', blue: '#80a9ed' };
const fonts = {
  serif: 'Georgia, "Noto Serif", serif', sans: 'system-ui, sans-serif',
  condensed: '"Roboto Condensed", sans-serif-condensed, sans-serif',
  mono: 'monospace', publisher: null,
};

export function label(value) {
  if (typeof value === 'string') return value;
  if (Array.isArray(value)) return value.map(label).filter(Boolean).join(', ');
  if (value?.name) return label(value.name);
  if (value && typeof value === 'object') return label(value.en || Object.values(value)[0]);
  return '';
}

export function themeColors(prefs) {
  const [background, foreground] = themes[prefs.theme] || themes.paper;
  const valid = value => typeof value === 'string' && /^#[0-9a-f]{6}$/i.test(value);
  return [valid(prefs.paper) ? prefs.paper : background, valid(prefs.text) ? prefs.text : foreground];
}

export function readTheme(prefs) {
  const [paper, text] = themeColors(prefs);
  document.documentElement.style.setProperty('--reading', paper);
  document.documentElement.style.setProperty('--readink', text);
  return [paper, text];
}

export class ReadingView {
  #host;
  #callbacks;
  #book;
  #ready = false;
  #selectionTimer;
  #autoFrame;
  #marks = new Map();
  #generation = 0;
  mode = 'book';
  prefs = { ...defaultPrefs };
  autoSpeed = 100;
  selection = null;
  location = null;
  view = null;

  constructor(host, callbacks) {
    this.#host = host;
    this.#callbacks = callbacks;
  }

  async open(item, position, prefs, marks) {
    this.close();
    const generation = this.#generation;
    this.item = item;
    this.prefs = { ...defaultPrefs, ...prefs };
    const source = await fetch('/book/' + item.id, { cache: 'no-store' });
    if (!source.ok) throw new Error('Import or download this book before reading.');
    const file = new File([await source.blob()], item.filename || (item.id + '.' + item.format));
    let book = documents.has(item.format)
      ? await openDocument(file, item.format, item.title)
      : (item.format === 'cbr' || item.format === 'cb7')
        ? await (await import('./archive.js')).openArchive(file)
        : await makeBook(file);
    let mode = item.format === 'pdf' ? 'pdf-page' : 'book';
    if (mode === 'pdf-page' && this.prefs.pdfMode === 'text') {
      const { pdfTextBook } = await import('./pdf-text.js');
      book = pdfTextBook(book);
      mode = 'pdf-text';
    }
    if (generation !== this.#generation) { book.destroy?.(); return; }
    this.mode = mode;
    this.#book = book;
    const view = this.view = document.createElement('foliate-view');
    view.addEventListener('relocate', event => {
      const info = event.detail;
      const raw = info.cfi || info.value || '';
      this.location = { cfi: typeof raw === 'string' ? raw : '', fraction: Math.max(0, Math.min(1, Number(info.fraction) || 0)), chapter: info.tocItem?.label || '', mode: this.mode };
      // Section indexes are physical pages only for fixed-layout PDFs.
      const physical = this.mode === 'pdf-page';
      const units = physical ? info.section : info.location;
      if (Number.isInteger(units?.current) && units.total > 0) {
        this.location.page = Math.min(units.current + 1, units.total);
        this.location.total = units.total;
        this.location.unit = physical ? 'page' : 'estimate';
      }
      this.#callbacks.position(this.location, this.#ready);
    });
    view.addEventListener('load', ({ detail }) => {
      this.#bindDocument(detail.doc, detail.index);
    });
    view.addEventListener('external-link', e => { e.preventDefault(); this.#callbacks.external(e.detail.href_ || e.detail.href); });
    view.addEventListener('create-overlay', ({ detail }) => {
      for (const annotation of this.#marks.values()) {
        if (annotation.cfi && !annotation.deleted && annotation.type !== 'bookmark' && this.matchMode(annotation)) {
          Promise.resolve(view.resolveNavigation(annotation.cfi)).then(target => {
            if (view === this.view && detail.index === target?.index) return view.addAnnotation({ value: annotation.cfi, color: annotation.color });
          }).catch(() => {});
        }
      }
    });
    view.addEventListener('draw-annotation', ({ detail }) => {
      detail.draw(Overlayer.highlight, { color: palette[detail.annotation.color] || palette.amber });
    });
    view.addEventListener('show-annotation', ({ detail }) => {
      const item = [...this.#marks.values()].find(mark => mark.cfi === detail.value);
      if (item) this.#callbacks.showMark(item);
    });
    const footnotes = new FootnoteHandler();
    footnotes.addEventListener('before-render', ({ detail }) => detail.view.renderer.setAttribute('flow', 'scrolled'));
    footnotes.addEventListener('render', ({ detail }) => this.#callbacks.footnote(detail.view));
    view.addEventListener('link', e => footnotes.handle(book, e)?.catch(() => view.goTo(e.detail.href)));
    this.#host.replaceChildren(view);
    await view.open(book);
    if (generation !== this.#generation) return;
    this.applyPreferences();
    view.renderer.addEventListener('scroll', () => this.#callbacks.scrolled?.(), { passive: true });
    this.setMarks(marks);
    try {
      if (position?.cfi && this.matchMode(position)) await view.goTo(position.cfi);
      else if (position?.cfi && item.format === 'pdf') {
        // The fixed and reflowed versions use the same PDF page indices.
        const navigation = await view.resolveNavigation(position.cfi);
        await view.goTo(Number.isInteger(navigation?.index) ? navigation.index : 0);
      }
      else {
        await view.init({ showTextStart: true });
        if (position?.fraction) await view.goToFraction(position.fraction);
      }
    } catch {
      await view.init({ showTextStart: true });
    }
    if (generation !== this.#generation) return;
    this.#ready = true;
    return {
      title: label(book.metadata?.title) || item.title,
      author: label(book.metadata?.author),
      language: label(book.metadata?.language) || 'en',
    };
  }

  applyPreferences() {
    const [paper, text] = readTheme(this.prefs);
    const renderer = this.view?.renderer;
    if (!renderer) return;
    const imported = /^local:([a-f0-9]{64})$/.exec(this.prefs.family || '');
    const font = imported ? 'CinderLocalFont, serif' : fonts[this.prefs.family];
    renderer.setAttribute('flow', this.prefs.flow === 'scroll' ? 'scrolled' : 'paginated');
    renderer.setAttribute('margin', String(this.prefs.margin) + 'px');
    renderer.setAttribute('max-inline-size', '740px');
    renderer.setAttribute('max-column-count', this.prefs.columns === 'one' ? '1' : '2');
    if (this.#book?.rendition?.layout === 'pre-paginated') {
      renderer.setAttribute('zoom', this.prefs.zoom || 'fit-width');
      renderer.setAttribute('spread', this.prefs.columns === 'one' ? 'none' : 'auto');
    }
    if (this.mode === 'pdf-page') {
      // Let the PDF renderer color the bitmap, including pages rendered after scrolling.
      renderer.pageColors = ['night', 'oled'].includes(this.prefs.theme)
        ? { background: paper, foreground: text, keepImages: true } : {};
    }
    const filtered = Boolean(this.prefs.paper || this.prefs.text || ['night','oled'].includes(this.prefs.theme));
    renderer.setStyles?.(
      (imported ? '@font-face{font-family:CinderLocalFont;src:url("' + location.origin + '/font/' + imported[1] + '");font-display:swap;}' : '') +
      'html{color:' + text + '!important;background:' + paper + '!important;font-size:' + this.prefs.size + 'px!important}' +
      'body{color:' + text + '!important;background:transparent!important;font-size:1rem!important;line-height:' + this.prefs.spacing + '!important;' +
      (font ? 'font-family:' + font + '!important;' : '') + '}' +
      'body p, body li{line-height:inherit!important;font-size:1rem!important;' +
        (font ? 'font-family:inherit!important;' : '') +
        (this.prefs.align === 'original' ? '' : 'text-align:' + this.prefs.align + '!important;') + '}' +
      (filtered ? 'p,span,h1,h2,h3,h4,li,blockquote,section { color:inherit!important;background-color:transparent!important } a{color:#b8dcbc!important}' : '') +
      '::selection{background:#aed4b8;color:#18271e}',
    );
  }

  matchMode(mark) {
    return (mark?.mode || (this.item?.format === 'pdf' ? 'pdf-page' : 'book')) === this.mode;
  }

  setMarks(marks) {
    const next = new Map(marks.filter(mark => !mark.deleted).map(mark => [mark.id, mark]));
    for (const mark of this.#marks.values()) {
      if (!next.has(mark.id) && mark.cfi) this.view?.deleteAnnotation({ value: mark.cfi })?.catch(() => {});
    }
    this.#marks = next;
    for (const mark of next.values()) {
      if (mark.cfi && mark.type !== 'bookmark' && this.matchMode(mark)) this.view?.addAnnotation({ value: mark.cfi, color: mark.color })?.catch(() => {});
    }
  }

  #bindDocument(doc, index) {
    if (!doc) return;
    doc.addEventListener('selectionchange', () => {
      clearTimeout(this.#selectionTimer);
      this.#selectionTimer = setTimeout(() => {
        const selection = doc.getSelection();
        const quote = selection?.toString().trim();
        this.selection = quote && !selection.isCollapsed
          ? { cfi: this.view.getCFI(index, selection.getRangeAt(0)), quote: quote.slice(0, 2800), selection }
          : null;
        this.#callbacks.selection(this.selection);
      }, 100);
    });
    let start = null;
    doc.addEventListener('pointerdown', event => { start = [event.clientX, event.clientY, performance.now()]; }, { passive: true });
    doc.addEventListener('click', event => {
      if (!start || performance.now() - start[2] > 430 || Math.abs(event.clientY - start[1]) > 8 || Math.abs(event.clientX - start[0]) > 8 ||
          doc.getSelection()?.toString() || event.target.closest?.('a,input,button,video,audio')) return;
      if (this.#callbacks.controlsHidden?.()) {
        this.#callbacks.toggleChrome();
        return;
      }
      const width = doc.documentElement.clientWidth;
      if (this.prefs.flow === 'pages' && width > 0 && event.clientX < width * 0.19) this.view.prev();
      else if (this.prefs.flow === 'pages' && width > 0 && event.clientX > width * 0.81) this.view.next();
      else this.#callbacks.toggleChrome();
    });
  }

  toc() { return this.#book?.toc || []; }
  pages() { return this.#book?.sections?.length || 0; }
  currentText() {
    return this.selection?.quote || this.view?.lastLocation?.range?.toString()?.trim()
      || this.view?.renderer?.getContents?.()[0]?.doc?.body?.textContent?.trim() || '';
  }
  goTo(target) { return this.view?.goTo(target); }
  fraction(value) { return this.view?.goToFraction(value); }
  clearSelection() { this.selection?.selection?.removeAllRanges(); this.selection = null; this.#callbacks.selection(null); }

  async find(query, receive) {
    const view = this.view;
    if (!view) return;
    let count = 0;
    for await (const group of view.search({ query })) {
      if (view !== this.view || count >= 100) return;
      for (const item of group.subitems || (group.cfi ? [group] : [])) {
        const text = item.excerpt?.match ? [item.excerpt.pre, item.excerpt.match, item.excerpt.post].filter(Boolean).join('') : String(item.excerpt || query);
        receive(item.cfi, text, group.label);
        if (++count === 100) return;
      }
    }
  }

  auto(active, finished) {
    cancelAnimationFrame(this.#autoFrame);
    const renderer = this.view?.renderer;
    if (!active || !renderer || !this.#ready) return false;
    if (this.prefs.flow !== 'scroll') {
      this.prefs.flow = 'scroll';
      this.applyPreferences();
    }
    const pane = renderer.shadowRoot?.getElementById('container') || renderer;
    let previous = performance.now(), remaining = 0, atEndSince = null;
    const advance = now => {
      const elapsed = Math.min(50, now - previous);
      previous = now;
      // Accumulate fractional pixels so very slow speeds still move on every display.
      remaining += Math.max(0, elapsed) * 0.04 * this.autoSpeed / 100;
      const delta = Math.floor(remaining);
      remaining -= delta;
      if (delta > 0) {
        const horizontal = renderer.scrollProp === 'scrollLeft'
          || (renderer.scrollProp == null && pane.scrollHeight <= pane.clientHeight + 2);
        const backwards = renderer.scrollProp === 'scrollLeft' || renderer.rtl;
        Element.prototype.scrollBy.call(pane, {
          top: horizontal ? 0 : delta,
          left: horizontal ? (backwards ? -delta : delta) : 0,
          behavior: 'instant',
        });
      }
      if (renderer.atEnd) atEndSince ??= now;
      else atEndSince = null;
      if (atEndSince !== null && now - atEndSince >= 900) finished();
      else this.#autoFrame = requestAnimationFrame(advance);
    };
    this.#autoFrame = requestAnimationFrame(advance);
    return true;
  }

  async cover() {
    const book = this.#book;
    if (!book?.getCover) return null;
    const data = await book.getCover();
    if (book !== this.#book || !data) return null;
    const blob = typeof data === 'string' ? await (await fetch(data)).blob() : data;
    const bitmap = await createImageBitmap(blob);
    const canvas = document.createElement('canvas');
    canvas.width = Math.min(240, bitmap.width);
    canvas.height = Math.round(bitmap.height * canvas.width / bitmap.width);
    canvas.getContext('2d').drawImage(bitmap, 0, 0, canvas.width, canvas.height);
    bitmap.close();
    return canvas.toDataURL('image/jpeg', 0.82).split(',')[1];
  }

  close() {
    ++this.#generation;
    cancelAnimationFrame(this.#autoFrame);
    clearTimeout(this.#selectionTimer);
    this.#ready = false;
    this.#marks.clear();
    this.location = null;
    this.selection = null;
    this.view?.close();
    this.view?.remove();
    this.view = null;
    this.#book?.destroy?.();
    this.#book = null;
  }
}
