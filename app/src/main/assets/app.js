import { localDay, formatDay, countVisit, withDates, readingSummary } from './reading-stats.js';
import { ReadingView, defaultPrefs, palette, themeColors } from './reader.js';

const $ = id => document.getElementById(id);
const APP_NAME = 'CinderLiber';
const SYNC_TITLE = APP_NAME + ' sync & backup';
const DEFAULT_READER = 'default';
const create = (tag, text, css) => {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (css) node.className = css;
  return node;
};
const button = (text, run, css = 'option') => {
  const node = create('button', text, css);
  node.onclick = () => Promise.resolve().then(run).catch(error => notice(error.message));
  return node;
};
const awaiting = new Map();
const sheetHistory = [];
let serial = 0, toastTimer, saveTimer, readingStart = 0;
let chromeTimer, syncInFlight;
let books = [], records = {}, connection = {}, current = null, auto = false, speaking = false;
let folderPaths = {}, folderPath = [], unfiled = false;
let preference = {}, shelfMode = 'All books', listeningNote = null;
let bookPreferences = {};
let installedFonts = [];
let footnoteView, footnoteHome, openGeneration = 0, openingBook = 0;
let dictionary = {};
let readerId = DEFAULT_READER, readers = [{ id: DEFAULT_READER, name: 'Reader' }], switchingReader = false;
let leavingBook = false;
try { preference = JSON.parse(localStorage.getItem('preferences')) || {}; } catch {}

function host(action, data = {}) {
  return new Promise((resolve, reject) => {
    if (!window.ReaderHost) { reject(new Error('Open this reader in the Android app.')); return; }
    const id = ++serial;
    const message = JSON.stringify({ id, action, data });
    // Mirror MainActivity's limit before WebView allocates the Android copy.
    if (message.length >= 750_000) {
      reject(new Error('This request is too large for the reader.'));
      return;
    }
    awaiting.set(id, { resolve, reject });
    try { ReaderHost.postMessage(message); }
    catch (error) { awaiting.delete(id); reject(error); }
  });
}
if (window.ReaderHost) ReaderHost.onmessage = event => {
  const message = JSON.parse(event.data);
  if (message.event === 'connectionChanged') {
    connection = message.value;
    if ($('sheet').open && $('sheet-title').textContent === SYNC_TITLE) syncPanel();
    notice(connection.status);
    if (connection.configured) synchronize(false).catch(() => {});
    return;
  }
  if (message.event === 'speechEnded') { speaking = false; $('audio').textContent = 'Listen'; return; }
  const pending = awaiting.get(message.id);
  if (!pending) return;
  awaiting.delete(message.id);
  if (message.error) pending.reject(new Error(message.error));
  else pending.resolve(message.value);
};

function notice(message) {
  if (!message) return;
  clearTimeout(toastTimer);
  const modal = $('sheet').open;
  const status = modal ? $('sheet-status') : $('toast');
  (modal ? $('toast') : $('sheet-status')).hidden = true;
  status.textContent = message;
  status.hidden = false;
  toastTimer = setTimeout(() => { status.hidden = true; }, 5500);
}

function openSheet(title, ...content) {
  if ($('sheet').open && $('sheet-title').textContent !== title) {
    sheetHistory.push({ title: $('sheet-title').textContent, content: [...$('sheet-body').childNodes], scroll: $('sheet').scrollTop });
  }
  showSheet(title, ...content);
}
function showSheet(title, ...content) {
  clearTimeout(chromeTimer);
  if (auto) setAutoScroll(false);
  if (current && chromeHidden()) setChromeHidden(false);
  if (footnoteView) {
    footnoteView.remove();
    footnoteView = null;
    footnoteHome = null;
  }
  $('sheet-title').textContent = title;
  $('sheet-status').hidden = true;
  $('sheet-body').replaceChildren(...content);
  if (!$('sheet').open) $('sheet').showModal();
  $('sheet').scrollTop = 0;
}
function closeSheet() {
  sheetHistory.length = 0;
  if ($('sheet').open) $('sheet').close();
}
function backInSheet() {
  const previous = sheetHistory.pop();
  if (!previous) { closeSheet(); return; }
  showSheet(previous.title, ...previous.content);
  $('sheet').scrollTop = previous.scroll;
}
$('sheet-close').onclick = closeSheet;
$('sheet').addEventListener('cancel', event => { event.preventDefault(); backInSheet(); });
$('sheet').addEventListener('close', () => {
  if (footnoteView) {
    footnoteView.remove();
    footnoteView = null;
    if (footnoteHome && current?.id === footnoteHome.id) reading.view?.renderer?.render?.();
    footnoteHome = null;
  }
});

function field(name, value = '', type = 'text') {
  const row = create('label', name, 'field');
  const input = create('input');
  input.type = type;
  input.value = value;
  row.append(input);
  return [row, input];
}
function pill(text, choices, selected, choose) {
  const row = create('div', undefined, 'pill-row');
  const caption = create('small', text);
  for (const [key, name] of choices) {
    const option = button(name, () => choose(key), key === selected ? 'active' : '');
    option.setAttribute('aria-pressed', String(key === selected));
    row.append(option);
  }
  const group = create('div');
  group.append(caption, row);
  return group;
}

function update(library) {
  if (!library || (library.reader || DEFAULT_READER) !== readerId) return;
  books = library.books.map(book => bookLabel(book));
  folderPaths = library.folders || {};
  records = library.reading;
  readers = library.readers || readers;
  $('reader-name').textContent = greetingName(readers.find(reader => reader.id === readerId));
  if ($('sheet').open) refreshReaderChoices();
  if (current) refreshMarks();
  renderLibrary();
}
function readerStorage(key) { return readerId === DEFAULT_READER ? key : key + ':' + readerId; }
function readerSetting(key) {
  try { return JSON.parse(localStorage.getItem(readerStorage(key))) || {}; } catch { return {}; }
}
function loadReader(library) {
  readerId = library.reader || DEFAULT_READER;
  bookPreferences = readerSetting('bookPreferences');
  dictionary = readerSetting('readingSeconds');
  update(library);
  $('switch-reader').disabled = false;
}
async function chooseReader(action, args) {
  if (switchingReader || current) return;
  switchingReader = true;
  ++openGeneration;
  $('switch-reader').disabled = true;
  try {
    const library = await host(action, args);
    shelfMode = 'All books';
    $('shelf').textContent = 'Filter';
    $('filter').value = '';
    closeSheet();
    loadReader(library);
    notice('Reading as ' + $('reader-name').textContent);

  } finally {
    switchingReader = false;
    $('switch-reader').disabled = false;
  }
}
function greetingName(reader) {
  return !reader || reader.id === DEFAULT_READER || !reader.name?.trim() ? 'Reader' : reader.name;
}
function refreshReaderChoices() {
  const list = $('reader-choices');
  if (!list) return;
  const named = readers.filter(reader => reader.id !== DEFAULT_READER);
  const choices = [...named, { id: DEFAULT_READER, name: 'Reader' }];
  list.replaceChildren(...choices.map(reader => {
    const selected = reader.id === readerId;
    const option = button('', () => selected ? closeSheet() :
      chooseReader('switchReader', { reader: reader.id }), 'option profile-choice');
    option.append(create('strong', greetingName(reader)),
      create('small', selected ? 'Current reader' : reader.id === DEFAULT_READER ? 'Default' : 'Select'));
    option.setAttribute('aria-pressed', String(selected));
    return option;
  }));
  if (!named.length) list.append(create('p', connection.configured
    ? 'Missing your name? Sync readers to get the names from Nextcloud.'
    : 'Connect to Nextcloud to find readers from your other devices, or add a name here.'));
}
function readerPanel() {
  if (switchingReader) return;
  const list = create('div');
  list.id = 'reader-choices';
  list.setAttribute('aria-live', 'polite');
  const [row, name] = field('New reader name');
  name.maxLength = 40;
  name.autocomplete = 'given-name';
  name.enterKeyHint = 'done';
  const add = button('Add reader', () => {
    const value = name.value.trim();
    if (!value) { name.focus(); return notice('Enter your name.'); }
    const existing = readers.find(reader => reader.id !== DEFAULT_READER &&
      reader.name.toLowerCase() === value.toLowerCase());
    if (existing?.id === readerId) return closeSheet();
    return existing ? chooseReader('switchReader', { reader: existing.id }) : chooseReader('addReader', { name: value });
  }, 'primary');
  name.onkeydown = event => {
    if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); add.click(); }
  };
  const sync = button(connection.configured ? 'Sync readers' : 'Connect to Nextcloud', async () => {
    if (!connection.configured) { closeSheet(); return syncPanel(); }
    sync.disabled = true;
    sync.textContent = 'Syncing…';
    try { await synchronize(false); }
    finally {
      sync.disabled = false;
      sync.textContent = 'Sync readers';
    }
    if (list.isConnected) {
      refreshReaderChoices();
      notice(connection.status || 'Sync finished.');
    }
  });
  openSheet('Choose reader', list, sync, row, add,
    create('p', 'Books are shared. Each reader keeps their own reading list, bookmarks and place.'));
  refreshReaderChoices();
}
$('switch-reader').onclick = readerPanel;

function positionOf(id) { return records['progress:' + id] || {}; }
function shelfDetails(book) {
  return readerId === DEFAULT_READER ? book : records['shelf:' + book.id] || {};
}
function saveShelfDetails(book, fields) {
  return readerId === DEFAULT_READER ? saveBook(book, fields)
    : saveRecord('shelf:' + book.id, { ...shelfDetails(book), ...fields });
}
function marksFor(id) {
  return Object.entries(records).filter(([key, mark]) => key.startsWith('mark:' + id + ':') && !mark.deleted)
    .map(([key, mark]) => ({ ...mark, id: key.split(':').at(-1) }))
    .sort((a, b) => a.fraction - b.fraction);
}
function progressText(id) {
  const fraction = positionOf(id).fraction;
  return typeof fraction === 'number' && fraction > 0 ? ' · ' + Math.round(fraction * 100) + '%' : '';
}
function cover(book) {
  const icon = create('div', undefined, 'cover');
  icon.dataset.tone = String(parseInt(book.id.slice(0, 2), 16) % 4);
  icon.append(create('span', (book.title || 'B').slice(0, 1), 'cover-glyph'));
  if (book.cover && book.local) {
    const img = create('img');
    img.alt = '';
    img.src = '/cover/' + book.id;
    img.onerror = () => img.remove();
    icon.append(img);
  }
  return icon;
}
function bookPaths(book) {
  return folderPaths[book.id] || [];
}
function pathStartsWith(path, prefix) {
  return prefix.every((name, index) => path[index] === name);
}
function showFolder(path, isUnfiled = false) {
  folderPath = path;
  unfiled = isUnfiled;
  renderLibrary();
  $('library').scrollTop = 0;
}
function renderFolders(matching, browsing) {
  const navigation = $('folder-nav');
  const folders = $('folders');
  navigation.replaceChildren();
  folders.replaceChildren();
  navigation.hidden = true;
  folders.hidden = true;
  if (!browsing) return matching;

  while (folderPath.length && !books.some(book => bookPaths(book).some(path => pathStartsWith(path, folderPath)))) {
    folderPath = folderPath.slice(0, -1);
  }
  if (folderPath.length || unfiled) {
    navigation.hidden = false;
    navigation.append(button('Shelves', () => showFolder([]), 'quiet'));
    folderPath.forEach((name, index) => {
      const separator = create('span', '›');
      separator.setAttribute('aria-hidden', 'true');
      navigation.append(separator);
      if (index < folderPath.length - 1) {
        navigation.append(button(name, () => showFolder(folderPath.slice(0, index + 1)), 'quiet'));
      } else {
        const currentFolder = create('span', name);
        currentFolder.setAttribute('aria-current', 'location');
        navigation.append(currentFolder);
      }
    });
    if (unfiled) {
      const currentFolder = create('span', 'Unfiled');
      currentFolder.setAttribute('aria-current', 'location');
      navigation.append(currentFolder);
    }
  }

  const children = new Map();
  const direct = [];
  const uncategorized = [];
  for (const book of matching) {
    const paths = bookPaths(book);
    if (!paths.length) uncategorized.push(book);
    if (unfiled) continue;
    if (paths.some(path => path.length === folderPath.length && pathStartsWith(path, folderPath))) direct.push(book);
    for (const path of paths) {
      if (path.length <= folderPath.length || !pathStartsWith(path, folderPath)) continue;
      const name = path[folderPath.length];
      if (!children.has(name)) children.set(name, new Set());
      children.get(name).add(book.id);
    }
  }
  if (unfiled) return uncategorized;

  const appendFolder = (name, count, open) => {
    const row = button('', open, 'quiet folder-row');
    const arrow = create('span', '›');
    arrow.setAttribute('aria-hidden', 'true');
    row.append(create('strong', name), create('span', count + (count === 1 ? ' book' : ' books'), 'folder-count'), arrow);
    folders.append(row);
  };
  const byName = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });
  for (const name of [...children.keys()].sort(byName.compare)) {
    const path = [...folderPath, name];
    appendFolder(name, children.get(name).size, () => showFolder(path));
  }
  if (!folderPath.length && uncategorized.length) {
    appendFolder('Unfiled', uncategorized.length, () => showFolder([], true));
  }
  folders.hidden = !folders.childElementCount;
  return direct;
}
let showingList = false;
const listStates = ['Want to Read', 'In Progress', 'Completed'];

function reachedChapter(position) {
  const label = (position.chapter || '').trim();
  return /^(?:chapter|ch\.?|book|part)\s+(?:0*1|one|i)\b|^(?:one|i|0*1)(?:$|[.:–—\s])/i.test(label);
}

function cleanBookText(value) {
  return (value || '').normalize('NFC').trim().replace(/\s+/gu, ' ');
}
function listTitle(title, author) {
  let name = cleanBookText(title);
  const by = cleanBookText(author);
  const same = (a,b) => a.localeCompare(b, undefined, { sensitivity: 'base' }) === 0;
  // Strip only a complete author credit separated from the title.
  if (by) {
    const credit = name.match(/^(.+?)\s+\(([^()]+)\)$/u);
    if (credit && same(credit[2], by)) name = credit[1];
    for (const separator of name.matchAll(/\s+[–—-]\s+|[–—:]\s*/gu)) {
      const left = name.slice(0, separator.index).trim();
      const right = name.slice(separator.index + separator[0].length).trim();
      if (right && same(left, by)) { name = right; break; }
      if (left && same(right, by)) { name = left; break; }
    }
  }
  const uniform = name === name.toUpperCase() || name === name.toLowerCase();
  const minor = /^(a|an|and|as|at|but|by|for|from|in|nor|of|on|or|the|to|with)$/;
  return name.replace(/[\p{L}\p{M}\d]+(?:['’][\p{L}\p{M}\d]+)*/gu, (word, index) => {
    const lower = word.toLowerCase();
    if (/^i$/i.test(word)) return 'I';
    if (/^(?:epub|pdf|html|xml|css|sql|isbn|diy|nasa|nato|adhd|bbc|fbi|cia|nyc|ny|nys|us|usb|pc|dvd|cd|ufo|ufos|sat|gmat|ged)$/i.test(word) && word === word.toUpperCase()) return word;
    if (!uniform && /^\p{Lu}{2,4}$/u.test(word) && /\p{Lu}\p{Ll}/u.test(name)) return word;
    if (index && minor.test(lower) && !/[:.!?–—-]\s*$/.test(name.slice(0,index)) &&
        /[\p{L}\d]/u.test(name.slice(index + word.length))) return lower;
    if (!uniform && word !== word.toUpperCase() && /.\p{Lu}/u.test(word)) return word;
    if (/^(?:ii|iii|iv|vi|vii|viii|ix|xi|xii|usa|uk|dna|ai|wwii)$/i.test(word)) return word.toUpperCase();
    return lower.replace(/^\p{L}|^[od]['’]\p{L}/u, part => part.toUpperCase());
  });
}
function listAuthor(value) {
  const author = cleanBookText(value);
  const text = author === author.toUpperCase() && /\p{Lu}{4}/u.test(author) ? author.toLowerCase() : author;
  return text.replace(/(^|[\s-])(\p{Ll})/gu, (_, space, letter) => space + letter.toUpperCase());
}
function bookLabel(book, metadata = {}) {
  const title = cleanBookText(metadata.title) || book.title || book.filename?.replace(/\.[^.]+$/, '') || 'Untitled';
  const author = listAuthor(metadata.author ?? book.author);
  return { ...book, ...metadata, title: listTitle(title, author), author };
}
function listOrder([, a], [, b]) {
  const lastRead = item => item.bookId ? positionOf(item.bookId).readAt || 0 : 0;
  if (a.status === listStates[1] && b.status === listStates[1]) {
    const difference = lastRead(b) - lastRead(a);
    if (difference) return difference;
  }
  return (b.added || 0) - (a.added || 0);
}

function listEntries() {
  const all = Object.entries(records).filter(([key]) => key.startsWith('list:'));
  const entries = all.filter(([, item]) => !item.deleted);
  const normalize = value => (value || '').trim().toLowerCase();
  for (const book of books) {
    const position = positionOf(book.id);
    if (!position.started && !reachedChapter(position) &&
        !marksFor(book.id).some(mark => mark.type === 'bookmark')) continue;
    const match = all.find(([, item]) => item.bookId === book.id) ||
      all.find(([, item]) => !item.bookId && normalize(listTitle(item.title, item.author)) === normalize(listTitle(book.title, book.author)) &&
        (!item.author || !book.author || normalize(item.author) === normalize(book.author)));
    if (match) {
      const [key, item] = match;
      if (!item.deleted && !item.manual && item.status === listStates[0])
        entries[entries.indexOf(match)] = [key, { ...item, bookId: book.id, status: listStates[1] }];
    } else {
      const id = book.id.slice(0, 32).replace(/^(.{8})(.{4})(.{4})(.{4})(.*)$/, '$1-$2-$3-$4-$5');
      entries.push(['list:' + id, { title: book.title, author: book.author, bookId: book.id,
        status: listStates[1], added: position.readAt || 0 }]);
    }
  }
  const linked = new Map(books.map(book => [book.id, book]));
  return entries.map(([key, entry]) => {
    const source = linked.get(entry.bookId);
    const author = listAuthor(source?.author || entry.author);
    return [key, { ...entry, title: listTitle(source?.title || entry.title, author), author }];
  });
}

async function saveEntry(key, entry) {
  const prior = records[key] || listEntries().find(([id]) => id === key)?.[1];
  entry = withDates(entry, prior, entry.bookId ? positionOf(entry.bookId) : {});
  if (records[key] || entry.status !== listStates[0]) entry.manual = true;
  await host('record', { key, value: entry, reader: readerId });
  records[key] = entry;

  closeSheet();
  renderLibrary();
  notice(entry.deleted ? 'Removed from reading list' : entry.title + ' · ' + entry.status);
}

function addToList() {
  const [titleRow, title] = field('Title');
  const [authorRow, author] = field('Author (optional)');
  title.maxLength = author.maxLength = 300;
  const choices = create('div');
  const normalize = text => (text || '').trim().toLocaleLowerCase();
  function matches() {
    choices.replaceChildren();
    const query = normalize(title.value);
    if (!query) return;
    for (const book of books.filter(b => normalize(b.title).includes(query)).slice(0, 8)) {
      choices.append(button([book.title, book.author].filter(Boolean).join(' · '), () => add(book)));
    }
  }
  async function add(book) {
    const by = listAuthor(book?.author || author.value);
    const name = listTitle(book?.title || title.value, by);
    if (!name) { title.focus(); return notice('Enter a book title.'); }
    const existing = listEntries().find(([, item]) => book && item.bookId === book.id ||
      normalize(item.title) === normalize(name) && (!by || !item.author || normalize(item.author) === normalize(by)));
    if (existing) return editEntry(...existing);
    await saveEntry('list:' + crypto.randomUUID(), {
      title: name, author: by, bookId: book?.id, status: listStates[0], added: Date.now()
    });
  }
  title.oninput = matches;
  openSheet('Add to reading list', titleRow, authorRow,
    button('Add to Want to Read', () => add(), 'primary'), choices);
}

function editReadingDates(key, entry, position) {
  const finished = entry.status === listStates[2];
  const [startRow, start] = field('Started', entry.startedOn || position.startedOn || '', 'date');
  const [finishRow, finish] = field('Finished', entry.finishedOn || '', 'date');
  start.max = finish.max = localDay();
  const message = create('p', '', 'stats-message');
  message.setAttribute('role', 'alert');
  openSheet('Reading dates', startRow, ...(finished ? [finishRow] : []), message,
    button('Save dates', async () => {
      if (!start.checkValidity() || (finished && !finish.checkValidity())) {
        message.textContent = 'Choose a date up to today.';
        return;
      }
      if (finished && start.value && finish.value && finish.value < start.value) {
        message.textContent = 'The finish date must be on or after the start date.';
        return;
      }
      await saveEntry(key, { ...entry, startedOn: start.value || undefined,
        finishedOn: finished && finish.value || undefined });
    }, 'primary'));
}

function readingStats(key, entry, book) {
  const position = entry.bookId ? positionOf(entry.bookId) : {};
  const marks = entry.bookId ? marksFor(entry.bookId) : [];
  const time = entry.bookId ? dictionary[entry.bookId] : 0;
  const section = create('section', undefined, 'book-stats');
  const done = entry.status === listStates[2];
  const percent = done ? 100 : Math.min(99, Math.round((position.fraction || 0) * 100));
  const header = create('div', undefined, 'stats-heading');
  header.append(create('strong', entry.status), create('span', done || position.readAt ? percent + '%' : ''));
  section.append(header);
  if (done || position.readAt) {
    const bar = create('progress');
    bar.max = 100;
    bar.value = percent;
    bar.setAttribute('aria-label', 'Reading progress');
    section.append(bar);
  }
  const list = create('dl');
  for (const [label, value] of readingSummary(entry, position, marks, time)) {
    list.append(create('dt', label), create('dd', value));
  }
  section.append(list);
  const stats = position.activity;
  if (stats) {
    const detail = stats.unit === 'estimate' ? 'Page counts use estimated reading locations. ' : '';
    section.append(create('p', detail + 'Since ' + formatDay(stats.since) +
      ', each page counts once per day after 3 seconds in view. Skipped pages don’t count.'));
  } else {
    section.append(create('p', book ? 'Page counts start as you read with this update.' :
      'This list entry has no linked book. You can enter your reading dates below.'));
  }
  return [section, button('Edit reading dates', () => editReadingDates(key, entry, position))];
}

function editEntry(key, entry) {
  const book = books.find(item => item.id === entry.bookId);
  openSheet(entry.title,
    ...(entry.status === listStates[0] ? [] : readingStats(key, entry, book)),
    ...(book ? [button('Open book', () => { closeSheet(); return openBook(book); })] : []),
    ...listStates.map(status => button(status, () => saveEntry(key, { ...entry, status }),
      status === entry.status ? 'primary' : 'option')),
    button('Remove from reading list', () => saveEntry(key, { ...entry, deleted: true })));
}

function renderReadingList() {
  const panel = $('reading-list');
  panel.replaceChildren(button('＋ Add book', addToList, 'primary'));
  const entries = listEntries();
  for (const status of listStates) {
    const group = entries.filter(([, entry]) => entry.status === status).sort(listOrder);
    panel.append(create('h2', status + ' (' + group.length + ')'));
    for (const [key, entry] of group) {
      const row = create('div', undefined, 'reading-row');
      const check = create('input');
      check.type = 'checkbox';
      check.checked = status === 'Completed';
      check.setAttribute('aria-label', 'Completed: ' + entry.title);
      check.onchange = async () => {
        check.disabled = true;
        const next = check.checked ? 'Completed' : entry.previous || 'In Progress';
        try {
          await saveEntry(key, { ...entry, status: next, previous: status });
        } catch (error) {
          check.checked = !check.checked;
          check.disabled = false;
          notice(error.message);
        }
      };
      const title = button(entry.title, () => editEntry(key, entry), 'reading-title');
      if (entry.author) title.append(create('small', entry.author));
      row.append(check, title);
      if (status === 'Want to Read') {
        row.append(button('Start', () => saveEntry(key, { ...entry, status: 'In Progress' }), 'quiet'));
      }
      panel.append(row);
    }
  }
}

$('browse-list').onclick = () => {
  showingList = true;
  renderLibrary();
  $('library').scrollTop = 0;
};

function renderLibrary() {
  const query = $('filter').value.trim().toLocaleLowerCase();
  const hasFolders = books.some(book => bookPaths(book).some(path => path.length));
  const folderView = hasFolders && localStorage.getItem('library-view') !== 'books';
  $('library-views').hidden = false;
  $('browse-folders').hidden = !hasFolders;
  $('browse-list').setAttribute('aria-pressed', String(showingList));
  $('reading-list').hidden = !showingList;
  $('library-content').hidden = showingList;
  if (showingList) {
    $('browse-folders').setAttribute('aria-pressed', 'false');
    $('browse-books').setAttribute('aria-pressed', 'false');
    renderReadingList();
    return;
  }
  $('browse-folders').setAttribute('aria-pressed', String(folderView));
  $('browse-books').setAttribute('aria-pressed', String(!folderView));
  const ordered = [...books].sort((a,b) => (positionOf(b.id).readAt || b.added || 0) - (positionOf(a.id).readAt || a.added || 0));
  const latest = !query && ordered.find(book => book.local && positionOf(book.id).readAt);
  const resume = $('resume');
  resume.hidden = !latest || folderView || shelfMode !== 'All books';
  resume.replaceChildren();
  if (latest) {
    const control = button('', () => openBook(latest), '');
    control.append(create('p', 'Continue reading'), create('h2', latest.title), create('p', [latest.author, progressText(latest.id).replace(/^ · /, '')].filter(Boolean).join(' · ')));
    resume.append(cover(latest), control, create('span', '›', 'resume-arrow'));
  }
  const matching = ordered.filter(book =>
    (shelfMode === 'All books' || (shelfMode === 'Favorites' && shelfDetails(book).favorite) ||
     (shelfMode === 'Finished' && (shelfDetails(book).finished || positionOf(book.id).fraction >= .995)) ||
     (shelfMode.startsWith('#') && (book.tags || []).includes(shelfMode.slice(1)))) &&
    (!query || [book.title, book.filename, book.author, book.format, ...(book.tags || []),
      ...bookPaths(book).map(path => path.join(' / '))].some(value => String(value || '').toLocaleLowerCase().includes(query))));
  const list = renderFolders(matching, folderView && !query);
  const grid = $('books');
  grid.className = localStorage.getItem('layout') === 'list' ? 'list' : '';
  grid.replaceChildren();
  $('library-tools').hidden = books.length === 0;
  $('empty').hidden = list.length !== 0 || !$('folders').hidden;
  $('empty').querySelector('h2').textContent = books.length ? 'No matching books' : 'Make yourself a shelf';
  $('empty').querySelector('p').textContent = books.length ? 'Try another search or shelf.' : 'Import a book to get started.';
  for (const book of list) {
    const node = button('', () => openBook(book), 'book-card');
    node.append(cover(book), create('span', book.title, 'name'),
      create('span', [book.author, book.format.toUpperCase()].filter(Boolean).join(' · ') + progressText(book.id) + (book.local ? '' : ' · Cloud'), 'mini'));
    grid.append(node);
  }
}
$('browse-folders').onclick = () => {
  showingList = false;
  localStorage.setItem('library-view', 'folders');
  showFolder([]);
};
$('browse-books').onclick = () => {
  showingList = false;
  localStorage.setItem('library-view', 'books');
  showFolder([]);
};
$('filter').oninput = renderLibrary;
$('view-mode').onclick = () => {
  localStorage.setItem('layout', localStorage.getItem('layout') === 'list' ? 'grid' : 'list');
  renderLibrary();
};
$('shelf').onclick = () => {
  const tags = new Set(books.flatMap(book => book.tags || []));
  openSheet('Filter books', ...['All books','Favorites','Finished', ...[...tags].sort().map(x => '#' + x)].map(name =>
    button(name, () => { shelfMode = name; $('shelf').textContent = name === 'All books' ? 'Filter' : name; closeSheet(); renderLibrary(); })));
};
$('import').onclick = () => Promise.resolve(host('pick')).then(async result => {
  if (!result) return;
  update(result.library);
  if (result.failures.length) notice(result.failures.join(' '));
  if (result.ids.length === 1) return openBook(books.find(book => book.id === result.ids[0]));
  if (syncInFlight) await syncInFlight;
  if (result.ids.length) await queueCopies(result.ids);
  if (result.ids.length) notice(result.ids.length + ' books imported.');
}).catch(error => notice(error.message));

async function saveRecord(key, value) {
  records[key] = value;
  await host('record', { key, value, reader: readerId });

}
async function saveBook(book, fields) {
  const value = bookLabel(book, fields);
  delete value.local;
  delete value.id;
  await host('record', { key: 'book:' + book.id, value });
  const next = bookLabel(book, fields);
  books = books.map(item => item.id === book.id ? next : item);
  if (current?.id === book.id) current = next;
  renderLibrary();
}
function persistPosition(reopened = false, bookmarked = false) {
  creditVisit();
  clearTimeout(saveTimer);
  if (!current || !reading.location) return Promise.resolve();
  const key = 'progress:' + current.id;
  const previous = records[key];
  const next = reading.location;
  // A restored page or a cover preview alone isn't evidence of reading.
  const started = bookmarked || !!previous?.started || reachedChapter(next) ||
    (previous?.firstCfi && previous.firstCfi !== next.cfi &&
      next.fraction > previous.firstFraction && (!next.chapter || !/^(cover|title page|copyright|contents|table of contents|dedication|acknowledgments|preface|introduction|foreword|prologue)\b/i.test(next.chapter) && next.fraction > previous.firstFraction + .02) && next.fraction < .99);
  const firstCfi = previous?.firstCfi || next.cfi;
  const firstFraction = previous?.firstFraction ?? next.fraction;
  const startedOn = previous?.startedOn || (started && !previous?.started &&
    (!previous?.readAt || bookmarked || previous.cfi !== next.cfi) ? localDay() : undefined);
  if (!reopened && !previous?.needsSave && previous && !!previous.started === !!started && previous.cfi === next.cfi && Math.abs(previous.fraction - next.fraction) < .000001 &&
      (!previous.mode || previous.mode === next.mode)) return Promise.resolve();
  return saveRecord(key, { ...reading.location, started: !!started, startedOn,
    activity: previous?.activity, firstCfi, firstFraction, readAt: Date.now() });
}
function seconds() {
  if (current && readingStart) {
    const delta = Math.max(0, Math.min(600, Math.round((Date.now() - readingStart) / 1000)));
    dictionary[current.id] = (dictionary[current.id] || 0) + delta;
    localStorage.setItem(readerStorage('readingSeconds'), JSON.stringify(dictionary));
    readingStart = Date.now();
  }
}
let visit = null;

function beginVisit(location) {
  if (!current || !location || document.hidden) return;
  if (visit?.id === current.id && visit.page === location.page && visit.unit === location.unit &&
      visit.total === location.total) return;
  visit = { id: current.id, page: location.page, total: location.total, unit: location.unit, at: Date.now() };
}
function creditVisit() {
  if (!visit || visit.id !== current?.id || !visit.page || Date.now() - visit.at < 3000) return;
  const key = 'progress:' + current.id;
  const position = records[key] || {};
  const activity = countVisit(position.activity, visit, localDay(visit.at));
  if (activity !== position.activity) records[key] = { ...position, activity, needsSave: true };
}

const reading = new ReadingView($('reader'), {
  position(info, ready) {
    creditVisit();
    if (ready) beginVisit(info);
    updateRibbon(info);
    $('seek').value = String(Math.round(info.fraction * 1000));
    $('progress').textContent = Math.round(info.fraction * 100) + '%';
    if (ready) {
      clearTimeout(saveTimer);
      saveTimer = setTimeout(() => persistPosition().catch(error => notice(error.message)), 330);
    }
  },
  selection(selected) { $('selection-actions').hidden = !selected; },
  showMark(mark) { markEditor(mark); },
  toggleChrome() { setChromeHidden(!chromeHidden()); },
  controlsHidden: chromeHidden,
  scrolled() { scheduleChrome(); },
  external(value) { openSheet('External link', create('p', String(value || ''))); },
  footnote(view) {
    openSheet('Footnote');
    footnoteView = view;
    footnoteHome = current;
    view.style.cssText = 'display:block;width:100%;height:270px';
    $('sheet-body').append(view);
  },
});
function chromeHidden() { return $('read').classList.contains('immersive'); }
function syncReaderChrome() {
  host('readerChrome', { hidden: chromeHidden(), keepAwake: Boolean(current && (auto || reading.prefs.keepAwake)) }).catch(() => {});
}
function setChromeHidden(hidden) {
  clearTimeout(chromeTimer);
  $('read').classList.toggle('immersive', hidden);
  for (const bar of $('read').querySelectorAll('.read-head, .read-foot')) bar.inert = hidden;
  syncReaderChrome();
}
function scheduleChrome(delay = 1200) {
  if (!current || !reading.prefs.hideChrome || chromeHidden() || $('sheet').open || reading.selection) return;
  clearTimeout(chromeTimer);
  chromeTimer = setTimeout(() => {
    if (current && !$('sheet').open && !reading.selection) setChromeHidden(true);
  }, delay);
}
function preferencesFor(id) { return { ...defaultPrefs, ...preference, ...bookPreferences[id] }; }

const scrollSpeed = $('auto-scroll-speed');
function updateAutoScrollSpeed() {
  const speed = scrollSpeed.valueAsNumber;
  reading.autoSpeed = speed;
  const rate = (speed / 100) + '×';
  $('auto-scroll-rate').value = rate;
  scrollSpeed.setAttribute('aria-valuetext', (speed / 100) + ' times normal speed');
  $('auto-scroll-slower').disabled = speed === Number(scrollSpeed.min);
  $('auto-scroll-faster').disabled = speed === Number(scrollSpeed.max);
}
function saveAutoScrollSpeed() {
  updateAutoScrollSpeed();
  localStorage.setItem(readerStorage('autoScrollSpeed'), scrollSpeed.value);
}
function setAutoScroll(active) {
  auto = reading.auto(active, () => {
    setAutoScroll(false);
    notice('End of book.');
  });
  $('auto-scroll-play').textContent = auto ? 'Pause' : 'Start';
  syncReaderChrome();
}
function showAutoScroll() {
  closeSheet();
  scrollSpeed.value = localStorage.getItem(readerStorage('autoScrollSpeed')) ?? '100';
  updateAutoScrollSpeed();
  $('auto-scroll').hidden = false;
  $('read').classList.add('auto-scroll-open');
  $('auto-scroll-open').setAttribute('aria-expanded', 'true');
}
function closeAutoScroll() {
  if (auto) setAutoScroll(false);
  $('auto-scroll').hidden = true;
  $('read').classList.remove('auto-scroll-open');
  $('auto-scroll-open').setAttribute('aria-expanded', 'false');
}
$('auto-scroll-open').onclick = () => $('auto-scroll').hidden ? showAutoScroll() : closeAutoScroll();
$('auto-scroll-close').onclick = () => {
  closeAutoScroll();
  if (!chromeHidden()) $('auto-scroll-open').focus();
};
$('auto-scroll-play').onclick = () => setAutoScroll(!auto);
scrollSpeed.oninput = updateAutoScrollSpeed;
scrollSpeed.onchange = saveAutoScrollSpeed;
$('auto-scroll-slower').onclick = () => { scrollSpeed.stepDown(); saveAutoScrollSpeed(); };
$('auto-scroll-faster').onclick = () => { scrollSpeed.stepUp(); saveAutoScrollSpeed(); };

async function openBook(book) {
  if (!book || switchingReader) return;
  const generation = ++openGeneration;
  openingBook = generation;
  try {
    if (connection.configured) {
      if (syncInFlight) await syncInFlight;
      if (generation !== openGeneration) return;
      book = books.find(item => item.id === book.id) || book;
    }
    if (!book.local) {
      notice('Downloading book…');
      update(await host('download', { id: book.id }));
      if (generation !== openGeneration) return;
      book = books.find(item => item.id === book.id);
    }
  } finally {
    if (openingBook === generation) openingBook = 0;
  }
  closeSheet();
  closeAutoScroll();
  if (book.local) {
    try { await queueCopies([book.id]); }
    catch (error) { notice(error.message); }
    if (generation !== openGeneration) return;
  }
  visit = null;
  current = book;
  updateRibbon(null);
  $('library').hidden = true;
  $('read').hidden = false;
  setChromeHidden(false);
  $('read-title').textContent = book.title;
  $('progress').textContent = '0%';
  $('seek').value = '0';
  $('selection-actions').hidden = true;
  readingStart = Date.now();
  try {
    const metadata = await reading.open(book, positionOf(book.id), preferencesFor(book.id), marksFor(book.id));
    if (generation !== openGeneration || !metadata) return;
    beginVisit(reading.location);
    if (positionOf(book.id).readAt || marksFor(book.id).some(mark => mark.type === 'bookmark') ||
        listEntries().some(([, entry]) => entry.bookId === book.id && entry.status === listStates[1])) {
      await persistPosition(true);
      if (generation !== openGeneration || book.id !== current?.id) return;
    }
    setChromeHidden(false);
    scheduleChrome(2600);
    const label = bookLabel(book, { ...metadata, author: cleanBookText(metadata.author) || book.author });
    metadata.title = label.title;
    metadata.author = label.author;
    $('read-title').textContent = label.title;
    if (metadata.title !== book.title || metadata.author !== (book.author || '') || !book.language) await saveBook(book, metadata);
    if (!book.cover) reading.cover().then(async jpeg => {
      if (jpeg) {
        await host('cover', { id: book.id, jpeg });
        await saveBook(books.find(item => item.id === book.id) || book, { cover: true });
      }
    }).catch(() => {});
  } catch (error) {
    if (generation === openGeneration) {
      await leaveBook(false);
      notice('Could not open the book. ' + (error?.message || 'Check that it is DRM-free and readable.'));
    }
  }
}
async function leaveBook(save = true) {
  if (leavingBook) return;
  leavingBook = true;
  try {
    ++openGeneration;
    closeAutoScroll();
    if (save) {
      seconds();
      await persistPosition();
    }
    reading.close();
    visit = null;
    current = null;
    setChromeHidden(false);
    if (speaking) await stopSpeech();
    readingStart = 0;
    closeSheet();
    $('read').hidden = true;
    $('library').hidden = false;
    renderLibrary();

  } finally {
    leavingBook = false;
  }
}
$('back').onclick = () => leaveBook().catch(error => notice(error.message));
window.goBackInReader = () => {
  if ($('sheet').open) backInSheet();
  else if (current && reading.selection) reading.clearSelection();
  else if (current && !$('auto-scroll').hidden) closeAutoScroll();
  else if (current) leaveBook().catch(error => notice(error.message));
  else if (leavingBook) return true;
  else if (openingBook) { ++openGeneration; openingBook = 0; }
  else if (showingList) { showingList = false; renderLibrary(); }
  else if ($('filter').value) { $('filter').value = ''; $('filter').blur(); renderLibrary(); }
  else if (shelfMode !== 'All books') { shelfMode = 'All books'; $('shelf').textContent = 'Filter'; renderLibrary(); }
  else if (unfiled || folderPath.length) showFolder(folderPath.slice(0, -1));
  else return false;
  return true;
};
$('seek').onchange = async () => reading.fraction(Number($('seek').value) / 1000);

function appearance() {
  const pref = reading.prefs;
  const hasPerBook = Boolean(bookPreferences[current.id]);
  const change = async (patch, rerender = true) => {
    if (hasPerBook) {
      bookPreferences[current.id] = { ...bookPreferences[current.id], ...patch };
      localStorage.setItem(readerStorage('bookPreferences'), JSON.stringify(bookPreferences));
    } else {
      preference = { ...preference, ...patch };
      localStorage.setItem('preferences', JSON.stringify(preference));
    }
    const needsReload = current.format === 'pdf' && 'pdfMode' in patch && patch.pdfMode !== pref.pdfMode;
    if (needsReload) {
      await persistPosition();
      await openBook(current);
      if (current) appearance();
    } else {
      reading.prefs = preferencesFor(current.id);
      reading.applyPreferences();
      setChromeHidden(false);
      if (rerender) appearance();
    }
  };
  const slide = (caption, key, min, max, step) => {
    const [row, slider] = field(caption + ' · ' + pref[key], String(pref[key]), 'range');
    slider.min = min; slider.max = max; slider.step = step; slider.value = pref[key];
    slider.oninput = () => { row.firstChild.textContent = caption + ' · ' + slider.value; };
    slider.onchange = () => change({ [key]: Number(slider.value) }, false).catch(error => notice(error.message));
    return row;
  };
  const check = (caption, key) => {
    const row = create('label', undefined, 'field check');
    const box = create('input');
    box.type = 'checkbox';
    box.checked = Boolean(pref[key]);
    box.onchange = () => change({ [key]: box.checked }, false).catch(error => notice(error.message));
    row.append(box, document.createTextNode(caption));
    return row;
  };
  const [paper, text] = themeColors(pref);
  const colorControls = create('div', undefined, 'reading-colors');
  for (const [key, label, value] of [['paper', 'Background color', paper], ['text', 'Text color', text]]) {
    const [row, input] = field(label, value, 'color');
    input.onchange = () => change({ [key]: input.value }, false).catch(error => notice(error.message));
    colorControls.append(row);
  }
  const fixed = current.format === 'pdf' && pref.pdfMode === 'page';
  openSheet('Appearance',
    bookmarkSetting(),
    ...(current.format === 'pdf' ? [pill('PDF view', [['page','Original pages'],['text','Reflow text']], pref.pdfMode, v => change({ pdfMode: v }))] : []),
    pill('Theme presets', [['paper','Paper'],['white','White'],['sepia','Sepia'],['night','Night'],['oled','Pure black']], pref.theme, v => change({ theme: v, paper: '', text: '' })),
    ...(fixed ? [create('p', 'Original pages keep their printed fonts. Choose Reflow text to adjust the font and text color.'),
      pill('Page fit', [['fit-width','Fit width'],['fit-page','Fit page']], pref.zoom, v => change({ zoom: v }))] : [colorControls]),
    pill('Layout', [['scroll','Continuous'],['pages','Pages']], pref.flow, v => change({ flow: v })),
    ...(!fixed ? [
      pill('Typeface', [['serif','Serif'],['sans','Sans'],['condensed','Condensed'],['mono','Mono'],['publisher','Publisher'],
        ...installedFonts.map(font => ['local:' + font.id, font.name])], pref.family, v => change({ family: v })),
      button('Import font', async () => {
        const font = await host('importFont');
        if (!font) return;
        installedFonts = await host('fonts');
        if (current) await change({ family: 'local:' + font.id });
      }),
      slide('Text size', 'size', 12, 44, 1),
      slide('Line spacing', 'spacing', 1, 2.4, .05),
      slide('Margins', 'margin', 0, 55, 1),
      pill('Alignment', [['original','Original'],['start','Start'],['justify','Justify']], pref.align, v => change({ align: v })),
    ] : []),
    pill('Columns', [['auto','Auto'],['one','One']], pref.columns, v => change({ columns: v })),
    check('Hide controls while reading', 'hideChrome'),
    check('Keep screen awake', 'keepAwake'),
    slide('Auto-scroll speed', 'speed', 10, 110, 1),
    slide('Read aloud speed', 'speech', 50, 200, 5),
    button(hasPerBook ? 'Use library defaults' : 'Customize this book separately', async () => {
      const previousPdfMode = reading.prefs.pdfMode;
      if (hasPerBook) delete bookPreferences[current.id];
      else bookPreferences[current.id] = { ...reading.prefs };
      localStorage.setItem(readerStorage('bookPreferences'), JSON.stringify(bookPreferences));
      const next = preferencesFor(current.id);
      if (current.format === 'pdf' && previousPdfMode !== next.pdfMode) {
        await persistPosition();
        await openBook(current);
      } else {
        reading.prefs = next;
        reading.applyPreferences();
        setChromeHidden(false);
      }
      if (current) appearance();
    }));
}
$('appearance').onclick = appearance;

function contents() {
  const items = [];
  function add(children, depth) {
    for (const node of children) {
      const option = button(node.label || 'Section', async () => { await reading.goTo(node.href); closeSheet(); });
      option.style.paddingInlineStart = Math.min(45, depth * 10) + 9 + 'px';
      items.push(option);
      add(node.subitems || node.children || [], depth + 1);
    }
  }
  add(reading.toc(), 0);
  const pages = reading.pages();
  if ((current.format === 'pdf' || !items.length) && pages > 1) {
    const [row, number] = field('Page or section number', '', 'number');
    number.min = 1; number.max = pages;
    items.unshift(row, button('Jump to page or section', async () => {
      const page = Math.max(1, Math.min(pages, Number(number.value) || 1));
      await reading.goTo(page - 1);
      closeSheet();
    }));
  }
  openSheet('Contents', ...(items.length ? items : [create('p', 'This book has no table of contents.')]));
}
$('navigation').onclick = contents;

async function jumpMark(mark) {
  if (mark.cfi && reading.matchMode(mark)) {
    try { await reading.goTo(mark.cfi); }
    catch { await reading.fraction(mark.fraction || 0); }
  } else await reading.fraction(mark.fraction || 0);
  closeSheet();
}
function multipleBookmarks() {
  return localStorage.getItem(readerStorage('multipleBookmarks')) === 'true';
}
function bookmarkSetting() {
  const label = create('label', undefined, 'field check');
  const box = create('input');
  box.type = 'checkbox';
  box.checked = multipleBookmarks();
  box.onchange = () => {
    localStorage.setItem(readerStorage('multipleBookmarks'), String(box.checked));
    notice(box.checked ? 'Each new bookmark gets its own color.' : 'The next new bookmark will replace the others in that book.');
  };
  label.append(box, document.createTextNode('Allow multiple bookmarks per book'));
  return label;
}
const ribbonColors = ['#ff5914', '#159cd6', '#b655ef', '#0aae75', '#ed3983', '#e89d00', '#526cf2', '#9bb71b'];
function ribbonColor(mark) {
  return mark.ribbon || ribbonColors[0];
}
function newBookmark(location) {
  const multiple = multipleBookmarks();
  const existing = marksFor(current.id).filter(mark => mark.type === 'bookmark');
  const used = new Set(existing.map(ribbonColor));
  let ribbon = ribbonColors[0];
  if (multiple) {
    ribbon = ribbonColors.find(color => !used.has(color));
    for (let i = 1; !ribbon; i++) {
      const candidate = 'hsl(' + (i * 137.508 % 360).toFixed(3) + 'deg 79% 48%)';
      if (!used.has(candidate)) ribbon = candidate;
    }
  }
  const id = multiple ? crypto.randomUUID() : '00000000-0000-4000-8000-000000000001';
  return { ...location, id, type: 'bookmark', ribbon };
}
function marksPanel() {
  const marks = marksFor(current.id);
  const saved = marks.filter(mark => mark.type === 'bookmark');
  const notes = marks.filter(mark => mark.type !== 'bookmark');
  const content = [create('h3', 'Bookmarks (' + saved.length + ')')];
  if (!saved.length) content.push(create('p', 'Tap the ribbon beside Scroll to save a page.'));
  saved.forEach((mark, index) => {
    const row = create('div', undefined, 'note-line');
    const percent = Math.round((mark.fraction || 0) * 100) + '%';
    const jump = button('', () => jumpMark(mark), 'option bookmark-jump');
    const icon = $('bookmark').querySelector('svg').cloneNode(true);
    icon.style.color = ribbonColor(mark);
    const text = create('span', (index + 1) + '. ' + [mark.chapter, percent].filter(Boolean).join(' · '));
    if (mark.note) text.append(create('small', mark.note));
    jump.append(icon, text);
    row.append(jump, button('Edit', () => markEditor(mark), 'quiet'));
    content.push(row);
  });
  content.push(bookmarkSetting());
  if (notes.length) content.push(create('h3', 'Highlights and notes'));
  for (const mark of notes) {
    const row = create('div', undefined, 'note-line');
    row.append(button(mark.quote || 'Note', () => jumpMark(mark)), button('Edit', () => markEditor(mark), 'quiet'));
    content.push(row);
  }
  openSheet('Marks', ...content, button('Export as Markdown', () => exportMarks(marks)));
}
$('annotations').onclick = marksPanel;

function bookmarkAt(location) {
  if (!current || !location?.cfi) return null;
  return marksFor(current.id).find(mark => mark.type === 'bookmark' && reading.matchMode(mark) && mark.cfi === location.cfi);
}
function updateRibbon(location) {
  const active = bookmarkAt(location);
  $('bookmark').style.setProperty('--saved-color', active ? ribbonColor(active) : ribbonColors[0]);
  $('bookmark').setAttribute('aria-pressed', String(!!active));
  $('bookmark').setAttribute('aria-label', active ? 'Remove bookmark' : 'Add bookmark');
}
function refreshMarks() {
  reading.setMarks(marksFor(current.id));
  updateRibbon(reading.location);
}
async function commitMark(mark) {
  const book = current;
  const key = 'mark:' + book.id + ':' + mark.id;
  const keepOtherBookmarks = multipleBookmarks() || !!records[key] && !records[key].deleted && mark.cfi === records[key].cfi;
  const removed = await host('record', { key, value: mark, reader: readerId, keepOtherBookmarks });
  if (book !== current) return;
  for (const id of removed || []) {
    const oldKey = 'mark:' + book.id + ':' + id;
    records[oldKey] = { ...records[oldKey], deleted: true };
  }
  records[key] = mark;
  refreshMarks();
  if (mark.type === 'bookmark' && !mark.deleted && !positionOf(book.id).started)
    await persistPosition(false, true);
}
$('bookmark').onclick = async () => {
  if (!reading.location || $('bookmark').disabled) return;
  const location = reading.location;
  const prior = bookmarkAt(location);
  $('bookmark').disabled = true;
  try {
    await commitMark(prior ? { ...prior, deleted: true } : newBookmark(location));
    notice(prior ? 'Bookmark removed.' : 'Bookmark saved.');
  } catch (error) { notice(error.message); }
  finally { $('bookmark').disabled = false; }
};
function selectionMark() {
  const selected = reading.selection;
  if (!selected) return null;
  return { id: crypto.randomUUID(), cfi: selected.cfi, quote: selected.quote, note: '',
    color: localStorage.getItem('markColor') || 'amber', fraction: reading.location?.fraction || 0,
    chapter: reading.location?.chapter || '', mode: reading.mode, type: 'highlight' };
}
$('make-highlight').onclick = async () => {
  const mark = selectionMark();
  if (!mark) return;
  try { await commitMark(mark); reading.clearSelection(); notice('Highlight saved.'); }
  catch (error) { notice(error.message); }
};
$('make-note').onclick = () => {
  const mark = selectionMark();
  if (mark) { reading.clearSelection(); markEditor(mark); }
};
$('copy-selection').onclick = async () => {
  const quote = reading.selection?.quote;
  if (quote) {
    try { await navigator.clipboard.writeText(quote); notice('Copied.'); }
    catch { openSheet('Selected text', create('p', quote)); }
    reading.clearSelection();
  }
};
function defineSelectedWord() {
  const selected = reading.selection;
  const term = selected?.selection?.toString().trim();
  if (!current || !term) return false;
  if (term.length > 96) {
    notice('Select a word or short phrase to define.');
    return true;
  }
  const loading = create('p', 'Looking up “' + term + '”…');
  openSheet('Define', loading);
  reading.clearSelection();
  const stillOpen = () => $('sheet').open && loading.parentNode === $('sheet-body');
  host('define', { term }).then(entries => {
    if (!stillOpen()) return;
    const result = create('dl', undefined, 'definitions');
    for (const entry of entries) {
      result.append(create('dt', [entry.word, entry.part].filter(Boolean).join(' · ')), create('dd', entry.definition));
    }
    showSheet('Define', create('h3', term),
      entries.length ? result : create('p', 'No entry in the offline dictionary.'),
      create('small', 'Open English Wordnet 2026, derived from Princeton WordNet · CC BY 4.0'));
  }).catch(error => {
    if (stillOpen()) showSheet('Define', create('p', error.message));
  });
  return true;
}
window.defineSelectedWord = defineSelectedWord;
$('define-selection').onpointerdown = event => event.preventDefault();
$('define-selection').onclick = defineSelectedWord;
function markEditor(mark) {
  const textarea = create('textarea');
  textarea.value = mark.note || '';
  textarea.placeholder = 'Write a note';
  textarea.maxLength = 4000;
  let color = mark.color || 'amber';
  const colors = create('div', undefined, 'pill-row');
  for (const [key, value] of Object.entries(palette)) {
    const colorButton = button(key[0].toUpperCase() + key.slice(1), () => {
      color = key;
      localStorage.setItem('markColor', key);
      for (const control of colors.children) control.style.outline = control === colorButton ? '2px solid var(--ember)' : '';
    }, '');
    colorButton.style.background = value;
    colorButton.style.outline = key === color ? '2px solid var(--ember)' : '';
    colors.append(colorButton);
  }
  const title = mark.type === 'bookmark' ? 'Bookmark' : 'Highlight';
  openSheet(title, create('p', mark.quote || mark.chapter || title),
    ...(mark.type === 'bookmark' ? [] : [colors]), textarea,
    button('Save', async () => { await commitMark({ ...mark, color, note: textarea.value }); closeSheet(); notice('Saved.'); }),
    button('Go to passage', () => jumpMark(mark)),
    button('Remove', async () => { await commitMark({ ...mark, deleted: true }); marksPanel(); }));
}
async function exportMarks(marks) {
  const text = '# ' + current.title + '\n\n' + marks.map(m =>
    '### ' + (m.chapter || m.type) + '\n\n' + (m.quote ? '> ' + m.quote.replace(/\n/g,'\n> ') + '\n\n' : '') + (m.note || '')).join('\n\n') +
    '\n\n' + (records['notebook:' + current.id]?.text || '');
  const result = await host('export', { text, mime: 'text/markdown', name: 'Reading notes.md' });
  if (result?.saved) notice('Notes exported.');
}

$('search').onclick = () => {
  const [row, input] = field('Search this book', '', 'search');
  const results = create('div');
  let queryVersion = 0;
  async function run() {
    const version = ++queryVersion, query = input.value.trim();
    if (!query) return;
    results.textContent = 'Searching…';
    let count = 0;
    await reading.find(query, (cfi, excerpt, chapter) => {
      if (version !== queryVersion) return;
      if (!count++) results.replaceChildren();
      const result = button(excerpt, async () => { await reading.goTo(cfi); closeSheet(); });
      if (chapter) result.title = chapter;
      results.append(result);
    });
    if (!count && version === queryVersion) results.textContent = 'No matches.';
  }
  input.onkeydown = event => { if (event.key === 'Enter') run().catch(error => notice(error.message)); };
  openSheet('Find', row, button('Search', run, 'primary'), results);
};

function bookNotebook() {
  const textarea = create('textarea');
  const key = 'notebook:' + current.id;
  textarea.value = records[key]?.text || '';
  textarea.maxLength = 14000;
  textarea.placeholder = 'Notes about this book';
  openSheet('Notebook', textarea, button('Save', async () => { await saveRecord(key, { text: textarea.value }); closeSheet(); notice('Notebook saved.'); }));
}

function bookDetails() {
  const book = current;
  const [title, titleInput] = field('Title', current.title);
  const [author, authorInput] = field('Author', current.author || '');
  const [tags, tagsInput] = field('Tags (comma-separated)', (current.tags || []).join(', '));
  const [rating, ratingInput] = field('Rating (0–5)', String(shelfDetails(book).rating || ''), 'number');
  const review = create('textarea');
  review.placeholder = 'Review';
  review.maxLength = 4000;
  review.value = shelfDetails(book).review || '';
  ratingInput.min = 0; ratingInput.max = 5;
  openSheet('Book details', title, author, tags, rating, review,
    button('Save', async () => {
      const details = { title: titleInput.value.trim().slice(0, 400) || book.title,
        author: authorInput.value.trim().slice(0, 400),
        tags: [...new Set(tagsInput.value.split(',').map(x => x.trim().slice(0, 80)).filter(Boolean))].slice(0, 24) };
      const personal = { rating: Math.max(0, Math.min(5, Math.round(Number(ratingInput.value) || 0))), review: review.value };
      if (readerId === DEFAULT_READER) await saveBook(book, { ...details, ...personal });
      else {
        await saveRecord('shelf:' + book.id, { ...shelfDetails(book), ...personal });
        await saveBook(book, details);
      }
      if (current?.id === book.id) $('read-title').textContent = current.title;
      closeSheet();
    }));
}
$('reader-more').onclick = () => {
  if (!current) return;
  seconds();
  const mins = Math.floor((dictionary[current.id] || 0) / 60);
  openSheet('Reading tools',
    button('Read without controls', () => { closeSheet(); setChromeHidden(true); }),
    button('Auto-scroll', showAutoScroll),
    button('Notebook', bookNotebook),
    button('Book details', bookDetails),
    button(shelfDetails(current).favorite ? 'Remove from favorites' : 'Add to favorites', async () => {
      await saveShelfDetails(current, { favorite: !shelfDetails(current).favorite }); closeSheet();
    }),
    button(shelfDetails(current).finished ? 'Mark as unread' : 'Mark as finished', async () => {
      await saveShelfDetails(current, { finished: !shelfDetails(current).finished }); closeSheet();
    }),
    button('Reading time on this device', () => openSheet('Reading time', create('p', mins + ' minutes with this book.'))),
    button('Remove from library…', () => {
      openSheet('Remove book', create('p', 'This hides the book on synced devices. Existing file copies and marks are retained.'),
        button('Remove', async () => { await saveBook(current, { removed: true }); await leaveBook(); }));
    }));
};

async function stopSpeech() {
  speaking = false;
  $('audio').textContent = 'Listen';
  await host('ttsStop');
}
$('audio').onclick = async () => {
  try {
    if (speaking) { await stopSpeech(); return; }
    const text = reading.currentText();
    if (!text) { notice('Select text or open a page with readable text.'); return; }
    await host('ttsStart', { text: text.slice(0, 35_000), language: current?.language || 'en', speed: reading.prefs.speech });
    speaking = true;
    $('audio').textContent = 'Stop';
  } catch (error) { notice(error.message); }
};

document.addEventListener('visibilitychange', () => {
  if (document.hidden && current) {
    if (auto) setAutoScroll(false);
    seconds();
    readingStart = 0;
    persistPosition().catch(() => {});
    visit = null;
  } else if (!document.hidden) {
    if (current) beginVisit(reading.location);
    if (current) readingStart = Date.now();

  }
});
async function synchronize(show = true) {
  if (!syncInFlight) {

    syncInFlight = host('sync').then(updated => {
      connection = updated.sync;
      update(updated.library);
      return true;
    }).catch(async error => {
      try { connection = await host('connection'); }
      catch { connection.status = error.message; }
      return false;
    }).finally(() => { syncInFlight = null; });
  }
  const success = await syncInFlight;
  if (show) {
    if ($('sheet').open && $('sheet-title').textContent === SYNC_TITLE) syncPanel();
    notice(connection.status || (success ? 'Reading sync finished.' : 'Reading sync could not finish.'));
  }
}
function backupActions() {
  return [
    button('Export reading data', async () => {
      const records = await host('backupData');
      const saved = await host('export', { name: APP_NAME + ' backup.json', mime: 'application/json', text: JSON.stringify({ version: 1, records }) });
      if (saved?.saved) notice('Reading backup exported.');
    }),
    button('Restore reading data', async () => {
      const restored = await host('restore');
      if (restored) { update(restored); notice('Reading data restored.'); }
    }),
  ];
}
async function queueCopies(ids) {
  const drive = connection.drive;
  if (!drive?.id || drive.copies === 'never') return;
  ids = ids.filter(id => !drive['done-' + id] && !drive.queue?.[id]);
  if (!ids.length) return;
  if (drive.copies === 'always') {
    connection = await host('drive', { ids });
    return;
  }
  const dialog = create('dialog');
  dialog.id = 'copy-choice';
  dialog.append(create('h2', 'Save to ' + drive.label + '?'),
    create('p', 'Copies go through Nextcloud at startup or Sync now. Change these choices in Sync.'));
  const mode = create('select');
  mode.setAttribute('aria-label', 'Bookmarks and reading position');
  mode.add(new Option('Only this device', 'local'));
  mode.add(new Option('Nextcloud', 'cloud'));
  mode.add(new Option('Nextcloud and ' + drive.label, 'drive'));
  mode.value = drive.reading || 'cloud';
  const label = create('label', 'Bookmarks, highlights and reading position for all readers', 'field');
  label.append(mode);
  dialog.append(label);
  for (const [copies, text] of [['always', 'Always copy imported and opened books'],
      ['ask', 'Copy this selection'], ['never', 'Never copy books'], ['skip', 'Skip this time']]) {
    dialog.append(button(text, () => dialog.close(copies), copies === 'always' ? 'primary' : 'option'));
  }
  document.body.append(dialog);
  const closed = new Promise(resolve => dialog.addEventListener('close', resolve, { once: true }));
  dialog.showModal();
  await closed;
  const copies = dialog.returnValue;
  dialog.remove();
  if (!copies || copies === 'skip') return;
  connection = await host('drive', { copies, reading: mode.value, ids: copies === 'never' ? [] : ids });
}

function driveSettings() {
  const drive = connection.drive || {};
  const panel = create('div');
  function setting(title, key, values, fallback) {
    const label = create('label', title, 'field');
    const select = create('select');
    for (const [value, text] of values) select.add(new Option(text, value));
    select.value = drive[key] ?? fallback;
    select.onchange = async () => {
      try {
        connection = await host('drive', { [key]: key === 'download' ? select.value === 'true' : select.value });
        syncPanel();
      } catch (error) { notice(error.message); }
    };
    label.append(select);
    panel.append(label);
  }
  panel.append(create('p', 'Sync runs at startup or when you tap Sync now. Offline changes wait for the next sync.'));
  if (drive.id) {
    setting('Copy imported and opened books to ' + drive.label, 'copies',
      [['ask', 'Ask me'], ['always', 'Automatically'], ['never', 'Never']], 'ask');
    panel.append(create('p', Object.keys(drive.queue || {}).length + ' awaiting confirmation · ' +
      Object.keys(drive).filter(key => key.startsWith('done-')).length + ' confirmed saved'));
  }
  const modes = [['cloud', 'Nextcloud'], ['local', 'Only this device']];
  if (drive.id) modes.push(['drive', 'Nextcloud and ' + drive.label]);
  setting('Bookmarks, highlights and reading position for all readers', 'reading', modes, 'cloud');
  panel.append(create('p', 'Device only stops sharing reading changes. Previous copies stay where they are.'));
  setting('New cloud books on this device', 'download',
    [['false', 'Download when opened'], ['true', 'Download new books during sync (uses data)']], false);
  return panel;
}

function syncPanel() {
  if (connection.configured) {
    const row = create('label', undefined, 'field check');
    const upload = create('input');
    upload.type = 'checkbox';
    upload.checked = connection.upload;
    upload.onchange = async () => {
      try { connection = await host('bookUploads', { enabled: upload.checked }); notice(connection.upload ? 'Book uploads enabled.' : 'Book uploads disabled.'); }
      catch (error) { upload.checked = !upload.checked; notice(error.message); }
    };
    row.append(upload, document.createTextNode('Also upload book files'));
    openSheet(SYNC_TITLE, create('p', connection.paired ? `Paired with ${connection.server}` : connection.server), create('p', connection.status), row, driveSettings(),
      button('Sync now', () => synchronize(true), 'primary'), ...backupActions(),
      button('Help with sync and VPN', readerHelp),
      button('Disconnect', async () => { connection = await host('disconnect'); syncPanel(); }));
    return;
  }
  const [pairingServer, pairingAddress] = field('Nextcloud server for pairing', connection.server || '', 'url');
  openSheet(SYNC_TITLE, create('p', 'Pair with a trusted Nextcloud server using a device request and pairing file.'),
    create('p', connection.status),
    button('Create device request', async () => {
      const request = await host('devicePairingRequest');
      const saved = await host('export', { name: 'CinderLiber device request.json', mime: 'application/json', text: JSON.stringify(request) });
      if (saved?.saved) notice('Device request saved. Send it to your trusted Nextcloud administrator to make a pairing file.');
    }),
    pairingServer,
    button('Open pairing file', async () => {
      const result = await host('pairDevice', { server: pairingAddress.value.trim() });
      if (!result) return;
      connection = result;
      syncPanel();
      await synchronize(true);
    }, 'primary'),
    button('Connect to an existing Nextcloud account', legacyConnection),
    button('Help with sync and VPN', readerHelp),
    ...backupActions());
}
function legacyConnection() {
  const [server, address] = field('Nextcloud server', connection.server || '', 'url');
  const [username, user] = field('Nextcloud username');
  const [password, pass] = field('Nextcloud app password', '', 'password');
  pass.autocomplete = 'new-password';
  openSheet(SYNC_TITLE, create('p', 'Connect your Nextcloud account to sync your reading.'),
    create('p', connection.status), server,
    button('Connect in browser', async () => { await host('login', { server: address.value.trim() }); notice('Approve access in Nextcloud, then return here.'); }, 'primary'),
    create('h3', 'Connect with an app password'), username, password,
    button('Connect', async () => {
      connection = await host('connect', { server: address.value.trim(), username: user.value.trim(), password: pass.value });
      pass.value = '';
      syncPanel();
      await synchronize(false);
    }), ...backupActions());
}
$('sync-settings').onclick = () => {
  syncPanel();
  host('connection').then(settings => { connection = settings; if ($('sheet-title').textContent === SYNC_TITLE && $('sheet').open) syncPanel(); }).catch(error => notice(error.message));
};
function readerHelp() {
  openSheet('How to use CinderLiber',
    create('h3', 'Read on this device'),
    create('p', 'Tap Import in the Library and choose an EPUB or PDF in Android Files. Imported books and reading data are stored on the device. You can read and switch readers offline.'),
    create('h3', 'Sync through a private VPN'),
    create('p', 'Connect your VPN in Android first if your Nextcloud server is only reachable over that VPN. Ask your administrator for the HTTPS address. In Sync, create a device request for an administrator-issued pairing file, or connect to your Nextcloud account. Tap Sync now to check the connection. Use the same account on each device to find the same reader profiles.'),
    create('h3', 'Use a directly reachable server'),
    create('p', 'For a Nextcloud server you can reach directly, enter its HTTPS address under Sync → Connect to an existing Nextcloud account. Approve access in the browser or enter a Nextcloud app password. Reading data syncs when the server is reachable. Enable Also upload book files if you want to download them on your other devices.'),
    create('h3', 'Browse a book catalog'),
    create('p', 'Tap Catalog and enter the HTTPS address of an OPDS catalog you can access. Connect your VPN first if the catalog is private. Open a title and download it to read offline. A catalog provides books. Nextcloud sync shares your reading data across devices.'),
    button('Open sync settings', syncPanel), button('Open book catalogs', catalogHome));
}
$('about').onclick = () => {
  const identity = create('div', undefined, 'about-identity');
  const mark = create('img');
  mark.src = 'branding/cinderliber-logo.webp';
  mark.alt = APP_NAME + ' by CinderCat';
  mark.width = 720;
  mark.height = 720;
  identity.append(mark);
  openSheet('About ' + APP_NAME, identity,
    create('p', 'Read freely. Ignite your curiosity.', 'about-tagline'),
    create('p', 'A private, independent e-reader and personal digital library supporting PDF and EPUB files.'),
    button('App updates', () => host('appUpdates')),
    button('How to use CinderLiber', readerHelp),
    button('cindercat.cc', () => host('openBrandWebsite')));
};
function bookmarksForCatalog() {
  try { return JSON.parse(localStorage.getItem('catalogs')) || []; } catch { return []; }
}
function catalogHome() {
  const [row, input] = field('OPDS catalog address', '', 'url');
  openSheet('Book catalogs', row, button('Open catalog', () => catalogBrowse(input.value.trim()), 'primary'),
    ...bookmarksForCatalog().map(item => {
      const row = create('div', undefined, 'note-line');
      row.append(button(item.title, () => catalogBrowse(item.url)),
        button('Remove', () => {
          localStorage.setItem('catalogs', JSON.stringify(bookmarksForCatalog().filter(catalog => catalog.url !== item.url)));
          catalogHome();
        }, 'quiet'));
      return row;
    }));
}
async function catalogBrowse(url) {
  if (!url) return;
  const loading = create('p', 'Opening catalog…');
  openSheet('Opening catalog…', loading);
  const stillLoading = () => $('sheet').open && loading.parentNode === $('sheet-body');
  try {
    const page = await host('catalog', { url });
    if (!stillLoading()) return;
    const items = page.items.map(item => button(item.title, async () => {
      if (item.navigation) return catalogBrowse(item.href);
      openSheet(item.title, create('p', new URL(item.href).hostname),
        button('Download and read', async () => {
          notice('Downloading book…');
          const result = await host('catalogDownload', item);
          update(result.library);
          await openBook(books.find(book => book.id === result.id));
        }, 'primary'), button('Back to catalog', backInSheet));
    }));
    showSheet(page.title,
      button('Catalog addresses', catalogHome),
      button('Save catalog', () => {
        localStorage.setItem('catalogs', JSON.stringify([...bookmarksForCatalog().filter(item => item.url !== page.url), { url: page.url, title: page.title }]));
        notice('Catalog saved.');
      }), ...(items.length ? items : [create('p', 'This page has no compatible books or subcatalogs.')]),
      ...(page.next ? [button('Next page', () => catalogBrowse(page.next))] : []));
  } catch (error) {
    if (stillLoading()) showSheet('Book catalogs', create('p', error.message), button('Back', backInSheet));
  }
}
$('catalog').onclick = catalogHome;
host('start').then(data => {
  connection = data.sync;
  loadReader(data.library);
  if (data.importError) notice(data.importError);
  if (connection.configured) synchronize(false);
  if (data.id) openBook(books.find(item => item.id === data.id)).catch(error => notice(error.message));


  host('fonts').then(fonts => { installedFonts = fonts; }).catch(() => {});
}).catch(error => notice(error.message));
