import { BaseCinemaProvider } from './providerBase.ts';
import type { BookingPlatform } from '../../types/index.ts';

export class DistrictProvider extends BaseCinemaProvider {
  readonly platform: BookingPlatform = 'District';
  readonly displayName = 'District';
  readonly websiteUrl = 'https://www.district.in';
}
