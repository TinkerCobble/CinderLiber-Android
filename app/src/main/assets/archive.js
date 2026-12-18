import { Archive } from './converters/archive/libarchive.js';
import { makeComicBook } from './engine/comic-book.js';

const formats = { jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', avif: 'image/avif' };
const maxImage = 32 * 1024 * 1024;

export async function openArchive(file) {
  if (file.size > 96 * 1024 * 1024) throw new Error('RAR and 7-Zip comics must be under 96 MB.');
  Archive.init({ workerUrl: new URL('./converters/archive/worker-bundle.js', import.meta.url).href });
  const archive = await Archive.open(file);
  try {
    const files = new Map();
    for (const { file: entry, path } of await archive.getFilesArray()) {
      const name = (path || '') + (entry?.name || '');
      const ext = name.split('.').pop().toLowerCase();
      if (!formats[ext]) continue;
      if (entry.size > maxImage) throw new Error('An image in this comic is too large.');
      files.set(name, { entry, mime: formats[ext] });
    }
    if (files.size === 0 || files.size > 1200) throw new Error('This comic has no supported images or contains too many pages.');
    const book = await makeComicBook({
      entries: [...files.keys()].map(filename => ({ filename })),
      getSize: name => files.get(name)?.entry.size || 0,
      async loadBlob(name) {
        const info = files.get(name);
        const image = await info.entry.extract();
        if (image.size > maxImage) throw new Error('An image in this comic is too large.');
        return image.slice(0, image.size, info.mime);
      },
    }, file);
    const destroy = book.destroy;
    book.destroy = () => {
      destroy?.();
      archive.close?.();
    };
    return book;
  } catch (error) {
    archive.close?.();
    throw error;
  }
}
