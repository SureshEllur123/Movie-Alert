import type {
  BookingPlatform,
  DiscoveredShow,
  MovieSearchResult,
  SeatSnapshot,
  TheatreSearchResult,
  Tracker,
} from '../../types/index.ts';
import { KNOWN_MOVIES, KNOWN_THEATRES } from './cinemaData.ts';
import { matchesTrackerFilters } from '../monitoring/filterMatcher.ts';
import {
  parseSeatsFromHtml,
  parseShowsFromHtml,
  platformForUrl,
  slugify,
  urlsForTracker,
} from './pageParser.ts';

/**
 * Honest provider implementation shared by BookMyShow and District.
 *
 * Neither platform offers an official public API. In the Android app the
 * native engine does the fetching; in a browser, direct fetches are usually
 * blocked by CORS, so checks go through the optional companion server
 * (VITE_API_BASE_URL, or same-origin /api when running `npm run dev`).
 * When a page cannot be fetched or parsed, this throws / returns empty —
 * it never fabricates shows or seats.
 */

function apiBase(): string | null {
  const configured = (import.meta as { env?: Record<string, string> }).env?.VITE_API_BASE_URL;
  if (configured) return configured.replace(/\/$/, '');
  if (typeof window !== 'undefined' && window.location.hostname !== 'appassets.androidplatform.net') {
    return ''; // same-origin companion server
  }
  return null;
}

async function fetchPageHtml(url: string): Promise<string> {
  const base = apiBase();
  if (base !== null) {
    const res = await fetch(`${base}/api/page?url=${encodeURIComponent(url)}`);
    if (!res.ok) {
      const detail = await res.text().catch(() => '');
      throw new Error(`Companion server could not fetch ${url} (HTTP ${res.status}) ${detail.slice(0, 160)}`);
    }
    const data = (await res.json()) as { html?: string };
    if (!data.html) throw new Error(`Companion server returned no page content for ${url}`);
    return data.html;
  }
  const res = await fetch(url, { headers: { Accept: 'text/html' } });
  if (!res.ok) throw new Error(`Provider returned HTTP ${res.status} for ${url}`);
  return res.text();
}

export abstract class BaseCinemaProvider {
  abstract readonly platform: BookingPlatform;
  abstract readonly displayName: string;
  abstract readonly websiteUrl: string;

  async searchMovies(query: string, _city: string): Promise<MovieSearchResult[]> {
    const q = query.toLowerCase().trim();
    if (!q) return KNOWN_MOVIES;
    const matched = KNOWN_MOVIES.filter(
      (m) => m.title.toLowerCase().includes(q) || m.languages.some((l) => l.toLowerCase().includes(q))
    );
    if (matched.length > 0) return matched;
    // The user's own typed title — not a claim that it exists on the platform.
    return [
      {
        id: `custom_${slugify(query)}`,
        title: query.trim(),
        languages: [],
        formats: [],
        posterUrl: '',
        isUpcoming: true,
      },
    ];
  }

  async searchTheatres(city: string, query?: string): Promise<TheatreSearchResult[]> {
    const q = (query || '').toLowerCase().trim();
    const list = (KNOWN_THEATRES[city] || []).filter((t) => t.platforms.includes(this.platform));
    if (!q) return list;
    return list.filter(
      (t) =>
        t.name.toLowerCase().includes(q) ||
        (t.chain && t.chain.toLowerCase().includes(q)) ||
        (t.area && t.area.toLowerCase().includes(q))
    );
  }

  async discoverShows(tracker: Tracker): Promise<DiscoveredShow[]> {
    const urls = urlsForTracker(this.platform, tracker);
    const errors: string[] = [];
    for (const url of urls) {
      try {
        const html = await fetchPageHtml(url);
        const shows = parseShowsFromHtml(html, url, this.platform, tracker).filter((show) =>
          matchesTrackerFilters(show, {
            selectedDates: tracker.selectedDates,
            timeFilter: tracker.timeFilter,
            language: tracker.language,
            theatres: tracker.theatres,
            theatreChains: tracker.theatreChains,
            platforms: tracker.platforms,
          })
        );
        if (shows.length > 0) return shows;
        errors.push(`${url}: no structured shows found on page`);
      } catch (err) {
        errors.push(err instanceof Error ? err.message : String(err));
      }
    }
    throw new Error(
      `${this.displayName} check could not read live shows. ${errors.join(' | ')}. ` +
        'Tip: paste the direct movie/theatre booking URL into the tracker for reliable monitoring.'
    );
  }

  async getSeatAvailability(show: DiscoveredShow): Promise<SeatSnapshot[]> {
    if (!show.bookingUrl || platformForUrl(show.bookingUrl) !== this.platform) return [];
    try {
      const html = await fetchPageHtml(show.bookingUrl);
      return parseSeatsFromHtml(html);
    } catch {
      return []; // unknown — UI shows an honest empty state
    }
  }

  getBookingUrl(movieName: string, theatreName: string, city: string, _date: string): string {
    if (this.platform === 'District') {
      return `https://www.district.in/movies/${slugify(movieName)}-movie-tickets-in-${slugify(city)}`;
    }
    return `https://in.bookmyshow.com/explore/movies-${slugify(city)}?q=${encodeURIComponent(movieName)}`;
  }

  async checkHealth(): Promise<{ status: 'operational' | 'degraded' | 'rate_limited'; message: string }> {
    return {
      status: 'degraded',
      message:
        `${this.displayName} has no official public API; checks parse public pages ` +
        'and may fail if the platform blocks automated access. Direct booking URLs work best.',
    };
  }
}
