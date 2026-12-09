/* Writes the test vectors of the Kotlin link code from the phone page's own JavaScript:
   node tools/make_vectors.mjs [path to batchi-chime] > app/src/test/resources/vectors.txt
   Each line is a name, then hex fields separated by spaces. */
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';

const chime = process.argv[2] || path.join(import.meta.dirname, '..', '..', 'batchi-chime');
for (const file of ['x8_remote.js', 'x8_bt.js']) vm.runInThisContext(readFileSync(path.join(chime, file), 'utf8'), { filename: file });
const B = globalThis.X8Bluetooth;
const hex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('') || '-';
const lines = [];

/* COBS: plain and encoded. */
const samples = [[], [0], [1], [0, 0], [1, 0, 2], Array.from(B.batStatus()),
    Array.from({ length: 253 }, (_, i) => i % 255 + 1), Array.from({ length: 254 }, (_, i) => i % 255 + 1),
    Array.from({ length: 255 }, (_, i) => i % 255 + 1), Array.from({ length: 600 }, (_, i) => (i * 7) % 256)];
for (const sample of samples) lines.push(`cobs ${hex(sample)} ${hex(B.cobsEncode(Uint8Array.from(sample)))}`);

/* Unlock packets: code, time, offset (as text), packet. */
for (const [code, time, offset] of [['493817', 1796800000, 600], ['000000', 1, 0], ['999999', 4294967295, -720], ['123456', 1765432100, -210], ['493817', 1796800001, 345]]) {
    lines.push(`unlock ${code} ${time} ${offset} ${hex(B.batUnlock(code, time, offset))}`);
}
lines.push(`status ${hex(B.batStatus())}`);
for (const bits of [0, 1, 2, 3]) lines.push(`stream ${bits} ${hex(B.batStream(bits & 1, bits & 2))}`);
/* Bat commands: command, argument, time, offset (as text), packet. The page takes a Date and
   the computer's own offset, so the offset is read back from the packet. */
for (const [command, argument, time] of [[1, 0, 1796800000], [1, 2, 1765432100], [2, 0, 1796800123]]) {
    const packet = B.batCommand(command, argument, new Date(time * 1000));
    const offset = ((packet[10] << 8 | packet[11]) << 16) >> 16;
    lines.push(`command ${command} ${argument} ${time} ${offset} ${hex(packet)}`);
}
for (const button of [B.BUTTON.REC, B.BUTTON.HOME]) lines.push(`button ${button} ${hex(B.pressButton(button))}`);
/* The 13 start-up requests as one write. */
lines.push(`startup ${B.startUpRequests().map(hex).join(',')} ${hex(B.startUpRequests().reduce((all, p) => all.concat(Array.from(B.frame(p))), []))}`);
console.log(lines.join('\n'));
