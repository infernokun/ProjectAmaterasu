import { keysymFor, typeText } from './novnc';

describe('typeText', () => {
  it('sends each character as its keysym, with Shift where a US keyboard needs it', () => {
    const keys: [number, string | null, boolean | undefined][] = [];
    typeText({ sendKey: (keysym, code, down) => keys.push([keysym, code, down]) }, 'aB!\r\n');
    expect(keys).toEqual([
      [0x61, null, undefined],
      [0xffe1, 'ShiftLeft', true], [0x42, null, undefined], [0xffe1, 'ShiftLeft', false],
      [0xffe1, 'ShiftLeft', true], [0x21, null, undefined], [0xffe1, 'ShiftLeft', false],
      [0xff0d, null, undefined],
    ]);
  });

  it('maps characters outside Latin-1 to Unicode keysyms', () => {
    expect(keysymFor('\t')).toBe(0xff09);
    expect(keysymFor('é')).toBe(0xe9);
    expect(keysymFor('€')).toBe(0x010020ac);
  });
});
