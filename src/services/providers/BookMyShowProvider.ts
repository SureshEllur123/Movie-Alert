import { BaseCinemaProvider } from './providerBase.ts';
import type { BookingPlatform } from '../../types/index.ts';

export class BookMyShowProvider extends BaseCinemaProvider {
  readonly platform: BookingPlatform = 'BookMyShow';
  readonly displayName = 'BookMyShow';
  readonly websiteUrl = 'https://in.bookmyshow.com';
}
