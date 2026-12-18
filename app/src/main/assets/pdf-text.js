// Keep one section per PDF page so position fractions remain comparable in
// the fixed-page and text layouts. The original PDF is always retained.
export function pdfTextBook(source) {
  async function extract(section, index) {
    const { items } = await section.getTextContent();
    const doc = document.implementation.createHTMLDocument('');
    const encoding = doc.createElement('meta');
    encoding.setAttribute('charset', 'utf-8');
    doc.head.prepend(encoding);
    doc.documentElement.lang = source.metadata?.language || 'en';
    const words = items.map(item => (item.str || '') + (item.hasEOL ? ' ' : '')).join('');
    const page = doc.createElement('section');
    page.setAttribute('aria-label', 'Page ' + (index + 1));
    const text = doc.createElement('p');
    text.textContent = words.trim()
      ? words.replace(/\s+/g, ' ').trim()
      : 'No selectable text on this page. Switch to Original pages to view it.';
    page.append(text);
    doc.body.append(page);
    return doc;
  }
  const sections = source.sections.map((section, index) => ({
    id: section.id,
    size: section.size || 1000,
    createDocument: () => extract(section, index),
    load: () => 'about:srcdoc',
    async loadContent() {
      const doc = await extract(section, index);
      return '<!doctype html>' + doc.documentElement.outerHTML;
    },
  }));
  return {
    metadata: source.metadata,
    toc: source.toc,
    pageList: source.pageList,
    sections,
    resolveHref: source.resolveHref.bind(source),
    splitTOCHref: source.splitTOCHref.bind(source),
    getTOCFragment: source.getTOCFragment.bind(source),
    isExternal: source.isExternal.bind(source),
    getCover: () => source.getCover?.(),
    destroy: () => source.destroy?.(),
  };
}
