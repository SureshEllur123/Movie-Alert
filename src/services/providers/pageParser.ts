import type {
  BookingPlatform,
  DiscoveredShow,
  SeatSnapshot,
  ShowAvailabilityStatus,
  Tracker,
} from '../../types/index.ts';

/**
 * Parses public BookMyShow / District HTML into structured shows when the
 * page contains machine-readable data (JSON-LD, __NEXT_DATA__,
 * __INITIAL_STATE__). Mirrors the native Kotlin parser. Returns an empty
 * list when nothing structured is present — callers must surface that as a
 * provider limitation, never fabricate shows.
 */

const TIME_REGEX = /\b(0?[1-9]|1[0-2]):([0-5]\d)\s*([AaPp][Mm])\b/;
const DATE_REGEX = /(20\d{2})-?(0[1-9]|1[0-2])-?(0[1-9]|[12]\d|3[01])/;

export function platformForUrl(url: string): BookingPlatform | null {
  try {
    const host = new URL(url).hostname.toLowerCase();
    if (host === 'bookmyshow.com' || host.endsWith('.bookmyshow.com')) return 'BookMyShow';
    if (host === 'district.in' || host.endsWith('.district.in')) return 'District';
    return null;
  } catch {
    return null;
  }
}

export function slugify(value: string): string {
  return value
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-|-$/g, '');
}

export function urlsForTracker(platform: BookingPlatform, tracker: Tracker): string[] {
  if (tracker.directUrl && platformForUrl(tracker.directUrl) === platform) {
    return [tracker.directUrl];
  }
  const city = slugify(tracker.city);
  const movie = slugify(tracker.movieName);
  if (platform === 'District') {
    return [
      `https://www.district.in/movies/${movie}-movie-tickets-in-${city}`,
      `https://www.district.in/movies?city=${city}&q=${encodeURIComponent(tracker.movieName)}`,
    ];
  }
  return [
    `https://in.bookmyshow.com/explore/movies-${city}?q=${encodeURIComponent(tracker.movieName)}`,
    `https://in.bookmyshow.com/${city}/movies/${movie}`,
  ];
}

interface ParseContext {
  movieName?: string;
  theatreName?: string;
  language?: string;
  format?: string;
  date?: string;
}

export function parseShowsFromHtml(
  html: string,
  pageUrl: string,
  platform: BookingPlatform,
  tracker: Tracker
): DiscoveredShow[] {
  const found = new Map<string, DiscoveredShow>();
  for (const blob of extractJsonBlobs(html)) {
    walk(blob, { movieName: tracker.movieName }, pageUrl, platform, tracker, found, 0);
  }
  return [...found.values()];
}

export function parseSeatsFromHtml(html: string): SeatSnapshot[] {
  const seats: SeatSnapshot[] = [];
  for (const blob of extractJsonBlobs(html)) collectSeats(blob, seats, 0);
  const seen = new Map<string, SeatSnapshot>();
  for (const seat of seats) seen.set(seat.seatId, seat);
  return [...seen.values()];
}

function walk(
  node: unknown,
  ctx: ParseContext,
  pageUrl: string,
  platform: BookingPlatform,
  tracker: Tracker,
  out: Map<string, DiscoveredShow>,
  depth: number
): void {
  if (depth > 14 || out.size > 300 || node === null || typeof node !== 'object') return;
  if (Array.isArray(node)) {
    for (const item of node) walk(item, ctx, pageUrl, platform, tracker, out, depth + 1);
    return;
  }
  const obj = node as Record<string, unknown>;
  const next: ParseContext = {
    movieName:
      firstString(obj, 'EventTitle', 'movieName', 'movieTitle', 'title', 'name') ?? ctx.movieName,
    theatreName:
      firstString(obj, 'VenueName', 'venueName', 'theatreName', 'cinemaName', 'venue', 'theatre') ??
      locationName(obj) ??
      ctx.theatreName,
    language: firstString(obj, 'EventLanguage', 'language') ?? ctx.language,
    format: firstString(obj, 'EventDimension', 'format', 'dimension') ?? ctx.format,
    date:
      parseDate(firstString(obj, 'ShowDateTime', 'startDate', 'date', 'showDate', 'DateCode')) ??
      ctx.date,
  };
  const show = tryExtractShow(obj, next, pageUrl, platform, tracker);
  if (show) out.set(show.id, show);
  for (const value of Object.values(obj)) {
    walk(value, next, pageUrl, platform, tracker, out, depth + 1);
  }
}

function tryExtractShow(
  obj: Record<string, unknown>,
  ctx: ParseContext,
  pageUrl: string,
  platform: BookingPlatform,
  tracker: Tracker
): DiscoveredShow | null {
  const rawTime = firstString(obj, 'ShowTime', 'showTime', 'time', 'startTime', 'ShowDateTime', 'startDate');
  if (!rawTime) return null;
  const parsedTime = parseTime(rawTime);
  if (!parsedTime) return null;
  const date = parseDate(rawTime) ?? ctx.date ?? parseDate(pageUrl);
  if (!date) return null;
  const movieName = ctx.movieName?.trim();
  if (!movieName) return null;
  const looksLikeShow = [
    'AvailStatus', 'SessionId', 'ShowTimeCode', 'Categories', 'availability',
    'offers', 'venueName', 'VenueName', 'theatreName', 'location', 'price', 'MinPrice',
  ].some((key) => key in obj);
  if (!looksLikeShow) return null;

  const theatreName = ctx.theatreName ?? 'See booking page';
  const language = ctx.language ?? 'Original';
  const id = [
    platform, slugify(theatreName), date, parsedTime.time24.replace(':', ''),
    slugify(language), slugify(movieName),
  ].join('_');
  const bookingCandidate = firstString(obj, 'bookingUrl', 'url', 'EventUrl');
  return {
    id,
    trackerId: tracker.id,
    movieName,
    theatreName,
    city: tracker.city,
    date,
    time: parsedTime.display,
    time24: parsedTime.time24,
    language,
    format: ctx.format ?? 'Standard',
    platform,
    bookingUrl:
      bookingCandidate && platformForUrl(bookingCandidate) ? bookingCandidate : pageUrl,
    availability: availabilityOf(obj),
    availableSeatsCount: firstInt(obj, 'availableSeats', 'availableSeatsCount', 'seatsAvailable') ?? 0,
    totalSeatsCount: firstInt(obj, 'totalSeats', 'totalSeatsCount', 'capacity') ?? 0,
    lastChecked: Date.now(),
    isNewRelease: false,
  };
}

function collectSeats(node: unknown, out: SeatSnapshot[], depth: number): void {
  if (depth > 8 || out.length > 1000 || node === null || typeof node !== 'object') return;
  if (Array.isArray(node)) {
    for (const item of node) collectSeats(item, out, depth + 1);
    return;
  }
  const obj = node as Record<string, unknown>;
  const seatId = firstString(obj, 'seatId', 'SeatId', 'seatNumber', 'SeatNumber', 'label');
  if (seatId && /^[A-Za-z]{1,3}\d{1,3}$/.test(seatId)) {
    const statusRaw = firstString(obj, 'status', 'Status', 'availability') ?? '';
    const available = obj.available === true || obj.isAvailable === true;
    const status: SeatSnapshot['status'] = available || /available/i.test(statusRaw)
      ? 'Available'
      : /booked|sold/i.test(statusRaw)
        ? 'Booked'
        : /block/i.test(statusRaw)
          ? 'TemporarilyBlocked'
          : 'Unavailable';
    const row = seatId.replace(/\d+$/, '').toUpperCase();
    const number = Number(seatId.replace(/^[A-Za-z]+/, ''));
    out.push({
      seatId: seatId.toUpperCase(),
      row,
      number,
      status,
      priceTier: firstString(obj, 'priceTier', 'category', 'Category'),
      price: firstInt(obj, 'price', 'Price'),
    });
  }
  for (const value of Object.values(obj)) collectSeats(value, out, depth + 1);
}

function availabilityOf(obj: Record<string, unknown>): ShowAvailabilityStatus {
  const availStatus = obj.AvailStatus;
  if (typeof availStatus === 'number') {
    if (availStatus === 0) return 'SoldOut';
    if (availStatus === 1 || availStatus === 2) return 'FillingFast';
    return 'Available';
  }
  const offers = obj.offers as Record<string, unknown> | undefined;
  const text = [
    firstString(obj, 'availability', 'Availability', 'status'),
    typeof offers?.availability === 'string' ? offers.availability : undefined,
  ]
    .filter(Boolean)
    .join(' ')
    .toLowerCase();
  if (text.includes('soldout') || text.includes('sold out')) return 'SoldOut';
  if (text.includes('almost')) return 'AlmostFull';
  if (text.includes('filling') || text.includes('fast')) return 'FillingFast';
  if (text.includes('instock') || text.includes('available')) return 'Available';
  return 'Unknown';
}

function locationName(obj: Record<string, unknown>): string | undefined {
  const location = obj.location;
  if (typeof location === 'string' && location.trim()) return location.trim();
  if (location && typeof location === 'object') {
    const name = (location as Record<string, unknown>).name;
    if (typeof name === 'string' && name.trim()) return name.trim();
  }
  return undefined;
}

function firstString(obj: Record<string, unknown>, ...keys: string[]): string | undefined {
  for (const key of keys) {
    const value = obj[key];
    if (typeof value === 'string' && value.trim()) return value.trim();
  }
  return undefined;
}

function firstInt(obj: Record<string, unknown>, ...keys: string[]): number | undefined {
  for (const key of keys) {
    const value = obj[key];
    if (typeof value === 'number') return Math.trunc(value);
    if (typeof value === 'string' && /^\d+$/.test(value)) return Number(value);
  }
  return undefined;
}

export function parseTime(raw: string): { display: string; time24: string } | null {
  const match = TIME_REGEX.exec(raw);
  if (match) {
    let hour = Number(match[1]);
    const minute = Number(match[2]);
    const ampm = match[3].toUpperCase();
    if (ampm === 'PM' && hour < 12) hour += 12;
    if (ampm === 'AM' && hour === 12) hour = 0;
    return displayTime(hour, minute);
  }
  const iso = /(?:T| )([01]\d|2[0-3]):([0-5]\d)/.exec(raw);
  if (iso) return displayTime(Number(iso[1]), Number(iso[2]));
  if (/^20\d{10}$/.test(raw.trim())) {
    return displayTime(Number(raw.slice(8, 10)), Number(raw.slice(10, 12)));
  }
  const plain = /^([01]\d|2[0-3]):([0-5]\d)$/.exec(raw.trim());
  if (plain) return displayTime(Number(plain[1]), Number(plain[2]));
  return null;
}

function displayTime(hour24: number, minute: number): { display: string; time24: string } {
  const ampm = hour24 >= 12 ? 'PM' : 'AM';
  const hour12 = hour24 === 0 ? 12 : hour24 > 12 ? hour24 - 12 : hour24;
  const pad = (n: number) => String(n).padStart(2, '0');
  return {
    display: `${pad(hour12)}:${pad(minute)} ${ampm}`,
    time24: `${pad(hour24)}:${pad(minute)}`,
  };
}

export function parseDate(raw: string | undefined | null): string | undefined {
  if (!raw) return undefined;
  const match = DATE_REGEX.exec(raw);
  return match ? `${match[1]}-${match[2]}-${match[3]}` : undefined;
}

function extractJsonBlobs(html: string): unknown[] {
  const blobs: unknown[] = [];
  const scriptRegex =
    /<script[^>]*(?:type=["']application\/ld\+json["']|id=["']__NEXT_DATA__["'])[^>]*>([\s\S]*?)<\/script>/gi;
  for (const match of html.matchAll(scriptRegex)) {
    const parsed = tryParseJson(match[1].trim());
    if (parsed !== undefined) blobs.push(parsed);
  }
  let index = html.indexOf('__INITIAL_STATE__');
  while (index >= 0) {
    const start = html.indexOf('{', index);
    if (start < 0) break;
    const jsonText = extractBalancedJson(html, start);
    if (jsonText) {
      const parsed = tryParseJson(jsonText);
      if (parsed !== undefined) blobs.push(parsed);
    }
    index = html.indexOf('__INITIAL_STATE__', index + 1);
  }
  return blobs;
}

function tryParseJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return undefined;
  }
}

function extractBalancedJson(text: string, start: number): string | null {
  let depth = 0;
  let inString = false;
  let escaped = false;
  const limit = Math.min(text.length, start + 2_000_000);
  for (let i = start; i < limit; i++) {
    const c = text[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (c === '\\') escaped = true;
      else if (c === '"') inString = false;
    } else if (c === '"') inString = true;
    else if (c === '{' || c === '[') depth++;
    else if (c === '}' || c === ']') {
      depth--;
      if (depth === 0) return text.slice(start, i + 1);
    }
  }
  return null;
}
