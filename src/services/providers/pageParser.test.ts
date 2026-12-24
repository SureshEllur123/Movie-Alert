import test from 'node:test';
import assert from 'node:assert/strict';
import {
  parseSeatsFromHtml,
  parseShowsFromHtml,
  platformForUrl,
  urlsForTracker,
} from './pageParser.ts';
import type { Tracker } from '../../types/index.ts';

const tracker: Tracker = {
  id: 't1',
  movieName: 'Test Movie',
  selectedDates: ['2026-12-26'],
  timeFilter: { type: 'any' },
  language: 'any',
  city: 'Hyderabad',
  theatres: [],
  platforms: ['BookMyShow'],
  alertPreferences: {
    newShowReleased: true,
    seatsBecomeBookable: true,
    newDatesAvailable: true,
    crossPlatformShow: true,
  },
  monitoringIntervalMinutes: 15,
  isActive: true,
  createdAt: 0,
  updatedAt: 0,
  discoveredShowsCount: 0,
  newSeatsAlertsCount: 0,
};

test('platformForUrl only accepts BookMyShow/District hosts', () => {
  assert.equal(platformForUrl('https://in.bookmyshow.com/buytickets/x'), 'BookMyShow');
  assert.equal(platformForUrl('https://www.district.in/movies/x'), 'District');
  assert.equal(platformForUrl('https://evil.example.com/bookmyshow.com'), null);
  assert.equal(platformForUrl('not a url'), null);
});

test('directUrl is preferred over constructed URLs', () => {
  const withDirect = { ...tracker, directUrl: 'https://in.bookmyshow.com/buytickets/test-movie/ET1' };
  assert.deepEqual(urlsForTracker('BookMyShow', withDirect), [withDirect.directUrl]);
  assert.ok(urlsForTracker('BookMyShow', tracker)[0].includes('bookmyshow.com'));
});

test('parses structured shows from __INITIAL_STATE__', () => {
  const html = `<html><script>window.__INITIAL_STATE__ = ${JSON.stringify({
    shows: [
      {
        EventTitle: 'Test Movie',
        VenueName: 'PVR Forum',
        ShowDateTime: '2026-12-26T19:30:00',
        AvailStatus: 3,
        EventLanguage: 'Telugu',
      },
    ],
  })};</script></html>`;
  const shows = parseShowsFromHtml(html, 'https://in.bookmyshow.com/x', 'BookMyShow', tracker);
  assert.equal(shows.length, 1);
  assert.equal(shows[0].theatreName, 'PVR Forum');
  assert.equal(shows[0].date, '2026-12-26');
  assert.equal(shows[0].time24, '19:30');
  assert.equal(shows[0].availability, 'Available');
});

test('unparseable page yields no shows (never fabricated)', () => {
  const shows = parseShowsFromHtml('<html><body>Coming soon</body></html>', 'https://in.bookmyshow.com/x', 'BookMyShow', tracker);
  assert.equal(shows.length, 0);
});

test('seats only when structured seat data exists', () => {
  assert.equal(parseSeatsFromHtml('<html><body>Book now</body></html>').length, 0);
  const html = `<script type="application/ld+json">${JSON.stringify({
    seats: [{ seatId: 'E4', status: 'Available' }, { seatId: 'E5', status: 'Booked' }],
  })}</script>`;
  const seats = parseSeatsFromHtml(html);
  assert.equal(seats.length, 2);
  assert.equal(seats.find((s) => s.seatId === 'E4')?.status, 'Available');
});
