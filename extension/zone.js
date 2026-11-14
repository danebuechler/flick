// Flick zone classifier: pure logic, no Shell imports, so it runs under plain gjs for tests.
//
// A pointer barrier on the screen edge reports "hit" events while the pointer pushes against it.
// Each event carries the blocked motion (dx, dy) and the time since the previous event (dt, ms).
// A flick is a push that is fast enough, long enough, and close enough to perpendicular to the
// edge, measured over a short sliding window. Thresholds come from protocol/gesture.json.

export const DEFAULTS = {
    min_velocity_px_s: 1400,
    max_angle_deg: 35,
    min_travel_px: 60,
    sample_window_ms: 80,
    cooldown_ms: 1200,
};

export class ZoneTracker {
    constructor(config = {}) {
        this.cfg = {...DEFAULTS, ...config};
        this.reset();
        this._lastFlick = -Infinity;
    }

    reset() {
        this._events = []; // [time, across, along, dt]
    }

    /**
     * Feed one barrier hit. `vertical` is true for a vertical barrier (left/right edge).
     * Returns null, or {flick: true, speed, angle, travel} once per flick.
     */
    hit({time, dx, dy, dt}, vertical = true) {
        const across = Math.abs(vertical ? dx : dy);
        const along = Math.abs(vertical ? dy : dx);
        this._events.push([time, across, along, Math.max(dt, 0)]);
        const start = time - this.cfg.sample_window_ms;
        while (this._events.length && this._events[0][0] < start)
            this._events.shift();
        let acrossSum = 0, alongSum = 0, span = 0;
        for (const [, a, l, d] of this._events) {
            acrossSum += a;
            alongSum += l;
            span += d;
        }
        span = Math.max(span, 1);
        const travel = Math.hypot(acrossSum, alongSum);
        const speed = (travel / span) * 1000;
        const angle = (Math.atan2(alongSum, acrossSum) * 180) / Math.PI;
        const result = {speed, angle, travel};
        if (time - this._lastFlick < this.cfg.cooldown_ms)
            return null;
        if (speed >= this.cfg.min_velocity_px_s && travel >= this.cfg.min_travel_px &&
            angle <= this.cfg.max_angle_deg) {
            this._lastFlick = time;
            this.reset();
            return {flick: true, ...result};
        }
        return null;
    }
}

/** Point on a quadratic arc from a to b, bowed by `lift` (fraction of the distance). */
export function arcPoint(a, b, lift, t) {
    const mx = (a.x + b.x) / 2, my = (a.y + b.y) / 2;
    const dx = b.x - a.x, dy = b.y - a.y;
    const len = Math.max(Math.hypot(dx, dy), 1);
    let nx = -dy / len, ny = dx / len;
    if (ny > 0) {
        nx = -nx;
        ny = -ny;
    }
    const c = {x: mx + nx * len * lift, y: my + ny * len * lift};
    const u = 1 - t;
    return {
        x: u * u * a.x + 2 * u * t * c.x + t * t * b.x,
        y: u * u * a.y + 2 * u * t * c.y + t * t * b.y,
    };
}

/** Decide what the zone sends from the selection or clipboard contents. */
export function classifyPayload({uris, text}) {
    const files = (uris || '').split(/\r?\n/).map(s => s.trim())
        .filter(s => s.startsWith('file://'));
    if (files.length)
        return {kind: 'files', files};
    const t = (text || '').trim();
    if (!t)
        return {kind: 'none'};
    if (/^(https?:\/\/[^\s/?#]+\S*|mailto:\S+)$/i.test(t))
        return {kind: 'url', value: t};
    return {kind: 'text', value: text};
}
