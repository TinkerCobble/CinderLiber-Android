// Calendar dates stay on the day the reader experienced, including across DST.
export function localDay(time = Date.now()) {
  const date = new Date(time);
  return new Date(time - date.getTimezoneOffset() * 60000).toISOString().slice(0, 10);
}

export function formatDay(day) {
  return day ? new Date(day + 'T12:00:00').toLocaleDateString(undefined,
    { month: 'short', day: 'numeric', year: 'numeric' }) : 'Not recorded';
}

export function withDates(entry, prior, position, today = localDay()) {
  const result = { ...entry };
  if (entry.status === 'In Progress' && prior?.status === 'Want to Read')
    result.startedOn ||= position.startedOn || today;
  if (entry.status !== 'Completed') delete result.finishedOn;
  else if (prior?.status !== 'Completed') result.finishedOn = today;
  return result;
}

// Count a page once per reading day. Navigation skips never add intervening pages.
// A compact bit per position keeps the current day's footprint bounded.
export function countVisit(previous, location, day) {
  const { unit, page, total } = location;
  if (!Number.isInteger(page) || page < 1 || page > total || !Number.isInteger(total) || total > 64000) return previous;
  const sameDay = previous?.lastDay === day;
  const sameScale = previous?.unit === unit && previous?.total === total;
  if (previous && !sameScale) {
    if (previous.unit === 'page' || unit !== 'page') return previous;
    previous = null;
  }
  const slot = (page - 1) >> 2;
  const bit = 1 << ((page - 1) % 4);
  // Older versions could append a copy of the suffix on each scroll tick.
  // Bound restored data too, without resetting the reader's historical counts.
  const seen = sameDay && typeof previous.seen === 'string'
    ? previous.seen.slice(0, Math.ceil(total / 4)) : '';
  const old = parseInt(seen[slot] || '0', 16);
  if (old & bit) return seen === previous.seen ? previous : { ...previous, seen };
  return {
    unit, total, since: previous?.since || day, lastDay: day,
    days: (previous?.days || 0) + (sameDay ? 0 : 1),
    pages: (previous?.pages || 0) + 1,
    // padEnd never shortens a string. Replace one digit, even when revisiting
    // a page before the last recorded page.
    seen: seen.slice(0, slot).padEnd(slot, '0') + (old | bit).toString(16) + seen.slice(slot + 1)
  };
}

export function readingSummary(entry, position, marks, seconds) {
  const done = entry.status === 'Completed';
  const start = entry.startedOn || position.startedOn;
  const finish = done && entry.finishedOn;
  const days = position.activity?.days || 0;
  const count = position.activity?.pages || 0;
  const estimate = position.activity?.unit === 'estimate';
  const pace = days ? (count / days).toLocaleString(undefined, { maximumFractionDigits: 1 }) : 'Not tracked yet';
  const stats = [['Started', formatDay(start)]];
  if (done) stats.push(['Finished', formatDay(finish)]);
  if (position.readAt) stats.push(['Last read', formatDay(localDay(position.readAt))]);
  if (start && (!done || finish)) {
    const span = 1 + (Date.parse(finish || localDay()) - Date.parse(start)) / 86400000;
    if (span > 0) stats.push([done ? 'Days to finish' : 'Days since start, incl. today', String(span)]);
  }
  stats.push(['Tracked reading days', days ? String(days) : 'Not tracked yet'],
    [estimate ? 'Estimated pages read' : 'Pages read', count ? count.toLocaleString() : 'Not tracked yet'],
    [estimate ? 'Est. pages per reading day' : 'Pages per reading day', pace]);
  if (position.unit === 'page' && position.page) stats.push(['Last page', position.page + ' of ' + position.total]);
  if (position.chapter) stats.push(['Last chapter', position.chapter]);
  if (seconds > 0) {
    const minutes = Math.floor(seconds / 60);
    stats.push(['Reading time on this device', minutes < 1 ? 'Under 1 min' :
      [minutes >= 60 ? Math.floor(minutes / 60) + ' hr' : '', minutes % 60 ? minutes % 60 + ' min' : ''].filter(Boolean).join(' ')]);
  }
  stats.push(['Bookmarks', String(marks.filter(m => m.type === 'bookmark').length)],
    ['Highlights', String(marks.filter(m => m.type === 'highlight').length)],
    ['Notes', String(marks.filter(m => m.note?.trim()).length)]);
  return stats;
}
