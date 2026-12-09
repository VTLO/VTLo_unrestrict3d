import {getRulesUrl} from '../rulesUrls';

describe('getRulesUrl', () => {
  it.each([
    [
      'android',
      'https://cdn.jsdelivr.net/gh/VTLO/VTLo_unrestrict3d@main/src/store/bundledDeviceRules/rules.android.json',
    ],
    [
      'ios',
      'https://cdn.jsdelivr.net/gh/VTLO/VTLo_unrestrict3d@main/src/store/bundledDeviceRules/rules.ios.json',
    ],
  ] as const)('points %s at the v2 rules file', (platform, url) => {
    expect(getRulesUrl(platform)).toBe(url);
  });
});
