// Run with: gjs -m extension/tests/zone_test.js
import {ZoneTracker, arcPoint, classifyPayload, describePayload, pickSelection, DEFAULTS} from '../zone.js';
import GLib from 'gi://GLib';

let failures = 0, count = 0;
function check(name, cond) {
    count++;
    if (!cond) {
        failures++;
        print(`FAIL ${name}`);
    } else {
        print(`ok   ${name}`);
    }
}

// Load the shared thresholds the same way the extension does.
const here = GLib.path_get_dirname(GLib.filename_from_uri(import.meta.url)[0]);
const [, bytes] = GLib.file_get_contents(`${here}/../../protocol/gesture.json`);
const spec = JSON.parse(new TextDecoder().decode(bytes)).desktop_zone;

function push(speed, angleDeg, {steps = 12, dt = 8, cfg = spec, vertical = true} = {}) {
    const t = new ZoneTracker(cfg);
    const rad = (angleDeg * Math.PI) / 180;
    const step = (speed * dt) / 1000;
    let r = null;
    for (let i = 1; i <= steps && !r; i++) {
        const across = step * Math.cos(rad), along = step * Math.sin(rad);
        r = t.hit({time: 1000 + i * dt, dx: vertical ? across : along, dy: vertical ? along : across, dt}, vertical);
    }
    return r;
}

check('spec thresholds match defaults', spec.min_velocity_px_s === DEFAULTS.min_velocity_px_s && spec.max_angle_deg === DEFAULTS.max_angle_deg);
check('fast straight push is a flick', push(3000, 0)?.flick === true);
check('1400 px/s is a flick', push(1400, 0)?.flick === true);
check('1390 px/s is not', push(1390, 0) === null);
check('34 deg is a flick', push(2500, 34)?.flick === true);
check('36 deg is not', push(2500, 36) === null);
check('short push (2 events) is not', push(5000, 0, {steps: 1}) === null);
check('top edge (horizontal barrier)', push(3000, 0, {vertical: false})?.flick === true);

const t = new ZoneTracker(spec);
let flicks = 0;
for (let i = 1; i <= 100; i++)
    if (t.hit({time: i * 8, dx: 40, dy: 0, dt: 8})) flicks++;
check('cooldown limits to one flick per 1.2 s burst', flicks === 1);

const a = {x: 0, y: 100}, b = {x: 100, y: 100};
check('arc starts at a', arcPoint(a, b, 0.28, 0).x === 0);
check('arc ends at b', Math.abs(arcPoint(a, b, 0.28, 1).x - 100) < 1e-9);
check('arc bows upward', arcPoint(a, b, 0.28, 0.5).y < 100);

check('files from uri-list', classifyPayload({uris: 'file:///tmp/a.txt\r\nfile:///tmp/b.txt\n'}).files.length === 2);
check('url', classifyPayload({text: ' https://example.org/x '}).kind === 'url');
check('text', classifyPayload({text: 'hello there'}).kind === 'text');
check('empty', classifyPayload({text: '  '}).kind === 'none');
check('url with spaces is text', classifyPayload({text: 'see https://example.org'}).kind === 'text');

// Which selection is sent
check('stale highlight loses to a newer copy', pickSelection({primaryTime: 100, clipboardTime: 200, primaryText: 'https://github.com/x'}) === 'clipboard');
check('newer highlight wins over an older copy', pickSelection({primaryTime: 300, clipboardTime: 200, primaryText: 'words'}) === 'primary');
check('empty highlight never wins', pickSelection({primaryTime: 300, clipboardTime: 200, primaryText: '  '}) === 'clipboard');
check('unknown times prefer the clipboard', pickSelection({primaryText: 'old'}) === 'clipboard');
check('dragging beats everything', pickSelection({dragging: true, primaryTime: 999, primaryText: 'x'}) === 'dnd');
check('copied files from the file manager', classifyPayload({uris: 'copy\nfile:///home/u/a%20b.txt\n'}).kind === 'files');
check('copied image', classifyPayload({image: {mime: 'image/png', bytes: new Uint8Array([1, 2])}, text: 'https://x.org/img.png'}).kind === 'image');
check('files beat an image', classifyPayload({uris: 'file:///a', image: {mime: 'image/png', bytes: new Uint8Array([1])}}).kind === 'files');
check('label for one file decodes the name', describePayload(classifyPayload({uris: 'file:///x/a%20b.txt'})) === 'a b.txt');
check('label for a link drops the scheme', describePayload({kind: 'url', value: 'https://github.com/a/b'}) === 'github.com/a/b');
check('label for text is quoted and short', describePayload({kind: 'text', value: 'hello   there'}) === '“hello there”');

// Drag-and-throw: steps recorded away from the edge, flick decided when the edge is reached
const dragT = new ZoneTracker(spec);
let r2 = null;
for (let i = 1; i <= 10; i++)
    r2 = dragT.hit({time: i * 8, dx: 24, dy: 2, dt: 8}, true, i === 10); // 3000 px/s, commit at the edge
check('fast drag into the edge is a flick (committed only at the edge)', r2?.flick === true);
const dragSlow = new ZoneTracker(spec);
let r3 = null;
for (let i = 1; i <= 10; i++)
    r3 = dragSlow.hit({time: i * 8, dx: 6, dy: 0, dt: 8}, true, i === 10); // 750 px/s
check('slow drag into the edge is not', r3 === null);

print(`${count - failures}/${count} passed`);
if (failures)
    imports.system.exit(1);
