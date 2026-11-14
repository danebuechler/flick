// Flick: top-bar indicator, notifications and the edge flick zone. All network work happens in
// flickd; this extension only talks to it over D-Bus, asynchronously.

import Clutter from 'gi://Clutter';
import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import GObject from 'gi://GObject';
import Meta from 'gi://Meta';
import Pango from 'gi://Pango';
import St from 'gi://St';

import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as MessageTray from 'resource:///org/gnome/shell/ui/messageTray.js';
import * as PanelMenu from 'resource:///org/gnome/shell/ui/panelMenu.js';
import * as PopupMenu from 'resource:///org/gnome/shell/ui/popupMenu.js';

import {FlickProxy, TEST_IFACE, errorMessage} from './dbus.js';
import {ZoneTracker, arcPoint, classifyPayload, describePayload, imageExtension, pickSelection} from './zone.js';

const BUS_NAME = 'org.flick.Daemon';
const OBJ_PATH = '/org/flick/Daemon';
const NOT_REACHABLE = 'not reachable on this network';
const TEXT_MIMES = ['text/plain;charset=utf-8', 'UTF8_STRING', 'text/plain', 'STRING'];
const FILE_MIMES = ['text/uri-list', 'x-special/gnome-copied-files'];

function human(n) {
    const u = ['B', 'KB', 'MB', 'GB'];
    let i = 0;
    while (n >= 1000 && i < u.length - 1) {
        n /= 1000;
        i++;
    }
    return `${i ? n.toFixed(1) : n} ${u[i]}`;
}

function loadGestureConfig(dir) {
    try {
        const [, bytes] = dir.get_child('gesture.json').load_contents(null);
        return JSON.parse(new TextDecoder().decode(bytes));
    } catch (e) {
        console.warn(`Flick: using built-in gesture defaults (${e.message})`);
        return {};
    }
}

const FlickIndicator = GObject.registerClass(
class FlickIndicator extends PanelMenu.Button {
    _init(ext) {
        super._init(0.0, 'Flick', false);
        this._ext = ext;
        this.add_child(new St.Icon({
            gicon: Gio.icon_new_for_string(`${ext.path}/icons/flick-symbolic.svg`),
            style_class: 'system-status-icon',
        }));

        this._status = new PopupMenu.PopupMenuItem('Flick', {reactive: false});
        this._status.label.add_style_class_name('flick-menu-title');
        this.menu.addMenuItem(this._status);

        this._devices = new PopupMenu.PopupMenuSection();
        this.menu.addMenuItem(this._devices);
        this.menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem('Transfers'));
        this._transfers = new PopupMenu.PopupMenuSection();
        this.menu.addMenuItem(this._transfers);
        this.menu.addMenuItem(new PopupMenu.PopupSeparatorMenuItem());

        this._sendClip = new PopupMenu.PopupMenuItem('Send clipboard to flick target');
        this._sendClip.connect('activate', () => ext.sendSelection('menu'));
        this.menu.addMenuItem(this._sendClip);

        this._zoneSwitch = new PopupMenu.PopupSwitchMenuItem('Flick zone on screen edge', ext.settings.get_boolean('zone-enabled'));
        this._zoneSwitch.connect('toggled', (_i, on) => ext.settings.set_boolean('zone-enabled', on));
        this.menu.addMenuItem(this._zoneSwitch);

        this._pairItem = new PopupMenu.PopupMenuItem('Pair new device');
        this._pairItem.connect('activate', () => {
            ext.startPairing();
            return Clutter.EVENT_STOP;
        });
        this.menu.addMenuItem(this._pairItem);
        this._code = new PopupMenu.PopupMenuItem('', {reactive: false});
        this._code.label.add_style_class_name('flick-pair-code');
        // The code must never be ellipsized; let the menu grow to fit it.
        this._code.label.clutter_text.ellipsize = Pango.EllipsizeMode.NONE;
        this._code.visible = false;
        this.menu.addMenuItem(this._code);
        this._codeHint = new PopupMenu.PopupMenuItem('', {reactive: false});
        this._codeHint.label.add_style_class_name('flick-pair-hint');
        this._codeHint.label.clutter_text.ellipsize = Pango.EllipsizeMode.NONE;
        this._codeHint.visible = false;
        this.menu.addMenuItem(this._codeHint);
    }

    setStatus(text) {
        this._status.label.text = text;
    }

    setDevices(devices, target) {
        this._devices.removeAll();
        const paired = devices.filter(d => d.paired);
        if (!paired.length) {
            this._devices.addMenuItem(new PopupMenu.PopupMenuItem('No paired devices yet', {reactive: false}));
            return;
        }
        for (const d of paired) {
            const state = d.online ? 'online' : NOT_REACHABLE;
            const item = new PopupMenu.PopupMenuItem(`${d.name}  ·  ${state}`);
            item.add_style_class_name(d.online ? 'flick-device-online' : 'flick-device-offline');
            item.setOrnament(d.id === target ? PopupMenu.Ornament.DOT : PopupMenu.Ornament.NONE);
            item.connect('activate', () => this._ext.settings.set_string('flick-target', d.id));
            this._devices.addMenuItem(item);
        }
    }

    setTransfers(rows) {
        this._transfers.removeAll();
        if (!rows.length) {
            this._transfers.addMenuItem(new PopupMenu.PopupMenuItem('Nothing in flight', {reactive: false}));
            return;
        }
        for (const r of rows) {
            const pct = r.total ? Math.floor((100 * r.done) / r.total) : 0;
            const item = new PopupMenu.PopupMenuItem(`${r.dir} ${r.peer}  ${pct}%  ${human(r.done)} / ${human(r.total)}`);
            item.connect('activate', () => this._ext.proxyCall('CancelTransfer', r.id));
            this._transfers.addMenuItem(item);
        }
    }

    showCode(code, hint) {
        this._code.visible = !!code;
        this._codeHint.visible = !!code;
        if (code) {
            this._code.label.text = `${code.slice(0, 3)} ${code.slice(3)}`;
            this._codeHint.label.text = hint;
        }
    }
});

export default class FlickExtension extends Extension {
    enable() {
        this.settings = this.getSettings();
        this._gesture = loadGestureConfig(this.dir);
        this._devices = [];
        this._progress = new Map(); // transfer id -> {done,total,peer,dir}
        this._offers = new Map();
        this._cancellable = new Gio.Cancellable();
        this._sigIds = [];

        this._indicator = new FlickIndicator(this);
        Main.panel.addToStatusArea(this.uuid, this._indicator);
        this._indicator.setStatus('Flick · connecting to flickd…');
        this._indicator.setTransfers([]);
        this._indicator.setDevices([], '');

        this._source = null;
        this._settingsIds = [
            this.settings.connect('changed::flick-target', () => this._render()),
            this.settings.connect('changed::zone-enabled', () => this._setupZone()),
            this.settings.connect('changed::zone-edge', () => this._setupZone()),
        ];

        // Async proxy creation: never blocks the compositor.
        new FlickProxy(Gio.DBus.session, BUS_NAME, OBJ_PATH, (proxy, error) => {
            if (error) {
                console.warn(`Flick: D-Bus proxy failed: ${error.message}`);
                return;
            }
            if (!this._indicator)
                return;
            this._proxy = proxy;
            this._connectSignals();
            this._ownerId = proxy.connect('notify::g-name-owner', () => this._refresh());
            this._refresh();
        }, this._cancellable, Gio.DBusProxyFlags.DO_NOT_AUTO_START);

        // Remember when the primary selection (highlight) and the clipboard (copy) last changed,
        // so a flick sends whichever you touched most recently.
        this._selTimes = {};
        this._selection = global.display.get_selection();
        this._selId = this._selection.connect('owner-changed', (_s, type, owner) => {
            this._selTimes[type] = owner ? GLib.get_monotonic_time() : 0;
        });
        this._monitorsId = Main.layoutManager.connect('monitors-changed', () => this._setupZone());
        this._setupZone();
        this._setupDnd();
        if (GLib.getenv('FLICK_EXTENSION_TEST') === '1')
            this._exportTestInterface();
    }

    disable() {
        this._cancellable?.cancel();
        this._cancellable = null;
        for (const id of this._settingsIds ?? [])
            this.settings.disconnect(id);
        this._settingsIds = null;
        if (this._proxy) {
            for (const id of this._sigIds)
                this._proxy.disconnectSignal(id);
            if (this._ownerId)
                this._proxy.disconnect(this._ownerId);
        }
        this._proxy = null;
        if (this._selId)
            this._selection.disconnect(this._selId);
        this._selId = 0;
        this._selection = null;
        if (this._monitorsId)
            Main.layoutManager.disconnect(this._monitorsId);
        this._monitorsId = 0;
        this._teardownZone();
        if (this._dnd) {
            for (const id of this._dndIds)
                this._dnd.disconnect(id);
            this._dnd = null;
        }
        if (this._codeTimer) {
            GLib.source_remove(this._codeTimer);
            this._codeTimer = 0;
        }
        if (this._pulseTimer) {
            GLib.source_remove(this._pulseTimer);
            this._pulseTimer = 0;
        }
        if (this._hideTimer) {
            GLib.source_remove(this._hideTimer);
            this._hideTimer = 0;
        }
        if (this._testExport) {
            this._testExport.unexport();
            this._testExport = null;
            Gio.bus_unown_name(this._testName);
        }
        this._source?.destroy();
        this._source = null;
        this._indicator?.destroy();
        this._indicator = null;
        this._offers = null;
        this._progress = null;
        this.settings = null;
    }

    // ------------------------------------------------------------------ D-Bus
    async proxyCall(method, ...args) {
        if (!this._proxy?.g_name_owner)
            throw new Error('flickd is not running');
        return this._proxy[`${method}Async`](...args);
    }

    _connectSignals() {
        const on = (name, fn) => this._sigIds.push(this._proxy.connectSignal(name, (_p, _s, args) => {
            try {
                fn(...args);
            } catch (e) {
                console.error(`Flick: ${name} handler: ${e.message}`);
            }
        }));
        on('DeviceOnline', () => this._refreshDevices());
        on('DeviceOffline', () => this._refreshDevices());
        on('TransferProgress', (id, dev, done, total) => {
            const p = this._progress.get(id) ?? {dir: '↕', peer: this._name(dev)};
            p.done = Number(done);
            p.total = Number(total);
            this._progress.set(id, p);
            this._renderTransfers();
        });
        on('IncomingOffer', (id, dev, name, count, total, first) => this._incomingOffer(id, name, count, Number(total), first));
        on('IncomingText', (dev, name, kind, content) => this._incomingText(name, kind, content));
        on('TransferDone', (id, dev, ok, detail) => this._transferDone(id, dev, ok, detail));
        on('PairingFinished', (dev, name, ok) => {
            this._indicator?.showCode(null);
            if (this._codeTimer) {
                GLib.source_remove(this._codeTimer);
                this._codeTimer = 0;
            }
            if (!ok && name === 'superseded')
                return; // the old code stopped working because a new one was issued
            this._notify(ok ? `Paired with ${name}` : 'Pairing failed', ok ? 'It is ready to send and receive.' : 'Choose Pair new device for a new code.');
            this._refreshDevices();
        });
        on('Error', (code, message) => {
            if (code !== 'pairing_failed')
                this._notify('Flick', message);
        });
    }

    _refresh() {
        if (!this._proxy?.g_name_owner) {
            this._indicator?.setStatus('flickd is not running');
            this._devices = [];
            this._render();
            return;
        }
        this.proxyCall('GetStatus').then(([json]) => {
            const st = JSON.parse(json);
            this._status = st;
            this._indicator?.setStatus(`${st.name} · ${st.addresses.join(', ') || '?'}:${st.port}`);
        }).catch(e => console.warn(`Flick: GetStatus: ${errorMessage(e)}`));
        this._refreshDevices();
    }

    _refreshDevices() {
        this.proxyCall('ListDevices').then(([json]) => {
            this._devices = JSON.parse(json);
            this._render();
        }).catch(() => {});
    }

    _name(id) {
        return this._devices.find(d => d.id === id)?.name ?? 'device';
    }

    _target() {
        const id = this.settings.get_string('flick-target');
        const paired = this._devices.filter(d => d.paired);
        return paired.find(d => d.id === id && d.online) ?? paired.find(d => d.online) ??
            paired.find(d => d.id === id) ?? null;
    }

    _render() {
        if (!this._indicator)
            return;
        this._indicator.setDevices(this._devices, this._target()?.id ?? '');
        this._renderZoneChips();
    }

    _renderTransfers() {
        const rows = [];
        for (const [id, p] of this._progress)
            rows.push({id, ...p});
        this._indicator?.setTransfers(rows);
    }

    // ------------------------------------------------------------------ notifications
    _getSource() {
        if (!this._source) {
            this._source = new MessageTray.Source({
                title: 'Flick',
                icon: Gio.icon_new_for_string(`${this.path}/icons/flick-symbolic.svg`),
            });
            this._source.connect('destroy', () => {
                this._source = null;
            });
            Main.messageTray.add(this._source);
        }
        return this._source;
    }

    _notify(title, body, actions = [], urgent = false) {
        const source = this._getSource();
        const n = new MessageTray.Notification({source, title, body});
        if (urgent) {
            n.urgency = MessageTray.Urgency.HIGH;
            n.resident = true;
        }
        for (const [label, cb] of actions)
            n.addAction(label, cb);
        source.addNotification(n);
        return n;
    }

    _incomingOffer(id, from, count, total, first) {
        const what = count === 1 ? first : `${count} files`;
        const n = this._notify(`${from} wants to send ${what}`, `${human(total)} · saved to ${this._status?.download_dir ?? '~/Downloads/Flick'}`, [
            ['Accept', () => {
                this._offers.delete(id);
                this._progress.set(id, {dir: '↓', peer: from, done: 0, total});
                this._renderTransfers();
                this.proxyCall('AcceptOffer', id).catch(e => this._notify('Could not accept', errorMessage(e)));
            }],
            ['Decline', () => {
                this._offers.delete(id);
                this.proxyCall('DeclineOffer', id).catch(() => {});
            }],
        ], true);
        this._offers.set(id, n);
    }

    _incomingText(from, kind, content) {
        const actions = [['Copy', () => St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, content)]];
        if (kind === 'url') {
            actions.unshift(['Open', () => Gio.AppInfo.launch_default_for_uri_async(content, null, null, null)]);
        }
        this._notify(kind === 'url' ? `Link from ${from}` : `Text from ${from}`, content.slice(0, 500), actions);
    }

    _transferDone(id, dev, ok, detail) {
        const p = this._progress.get(id);
        this._progress.delete(id);
        this._renderTransfers();
        this._offers?.get(id)?.destroy();
        this._offers?.delete(id);
        if (detail === 'delivered')
            return; // text and links: the zone animation already confirmed it
        if (ok && detail.startsWith('/')) {
            const file = Gio.File.new_for_path(detail);
            this._notify(`Received from ${this._name(dev)}`, file.get_basename(), [
                ['Open', () => Gio.AppInfo.launch_default_for_uri_async(file.get_uri(), null, null, null)],
                ['Show folder', () => Gio.AppInfo.launch_default_for_uri_async(file.get_parent().get_uri(), null, null, null)],
            ]);
        } else if (ok) {
            this._notify(`Sent to ${this._name(dev)}`, 'SHA-256 verified on the other device.');
        } else if (p || detail !== 'declined') {
            this._notify('Transfer stopped', detail);
        }
    }

    // ------------------------------------------------------------------ pairing
    startPairing() {
        this.proxyCall('StartPairing').then(([code]) => {
            const st = this._status;
            const addr = st ? `${st.addresses[0] ?? 'this computer'}:${st.port}` : '';
            let left = 120;
            const update = () => this._indicator?.showCode(code, `Type this on the other device · ${left}s · ${addr}`);
            update();
            if (this._codeTimer)
                GLib.source_remove(this._codeTimer);
            this._codeTimer = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, 1, () => {
                left--;
                if (left <= 0 || !this._indicator) {
                    this._indicator?.showCode(null);
                    this._codeTimer = 0;
                    return GLib.SOURCE_REMOVE;
                }
                update();
                return GLib.SOURCE_CONTINUE;
            });
        }).catch(e => this._notify('Cannot pair', errorMessage(e)));
    }

    // ------------------------------------------------------------------ flick zone
    _edgeGeometry() {
        const m = Main.layoutManager.primaryMonitor;
        if (!m)
            return null;
        const panel = Main.layoutManager.panelBox.height;
        if (this.settings.get_string('zone-edge') === 'top') {
            return {vertical: false, x1: m.x + 1, y1: m.y, x2: m.x + m.width - 1, y2: m.y,
                direction: Meta.BarrierDirection.POSITIVE_Y, monitor: m};
        }
        return {vertical: true, x1: m.x + m.width, y1: m.y + panel, x2: m.x + m.width, y2: m.y + m.height,
            direction: Meta.BarrierDirection.NEGATIVE_X, monitor: m};
    }

    _setupZone() {
        this._teardownZone();
        if (!this.settings.get_boolean('zone-enabled'))
            return;
        const g = this._edgeGeometry();
        if (!g)
            return;
        this._zoneGeom = g;
        this._tracker = new ZoneTracker(this._gesture.desktop_zone ?? {});
        this._barrier = new Meta.Barrier({
            backend: global.backend,
            x1: g.x1, y1: g.y1, x2: g.x2, y2: g.y2,
            directions: g.direction,
        });
        this._barrierHitId = this._barrier.connect('hit', (_b, ev) => this._onHit(ev));
        this._barrierLeftId = this._barrier.connect('left', () => {
            this._tracker?.reset();
            this._showZone(false);
        });

        // The zone overlay: a slim glowing strip with one chip per paired device.
        const m = g.monitor;
        this._zone = new St.BoxLayout({
            style_class: 'flick-zone',
            orientation: g.vertical ? Clutter.Orientation.VERTICAL : Clutter.Orientation.HORIZONTAL,
            reactive: false,
            opacity: 0,
            visible: false,
        });
        Main.layoutManager.addTopChrome(this._zone);
        if (g.vertical) {
            this._zone.set_position(m.x + m.width - 220, m.y + Main.layoutManager.panelBox.height + 24);
            this._zone.set_size(208, -1);
        } else {
            this._zone.set_position(m.x + m.width / 2 - 260, m.y + Main.layoutManager.panelBox.height + 12);
        }
        this._renderZoneChips();
    }

    _teardownZone() {
        if (this._barrier) {
            this._barrier.disconnect(this._barrierHitId);
            this._barrier.disconnect(this._barrierLeftId);
            this._barrier.destroy();
            this._barrier = null;
        }
        this._zone?.destroy();
        this._zone = null;
        this._tracker = null;
    }

    _renderZoneChips() {
        if (!this._zone)
            return;
        this._zone.destroy_all_children();
        const header = new St.Label({text: 'Flick to', style_class: 'flick-zone-title'});
        this._zone.add_child(header);
        this._zoneTitle = header;
        const target = this._target();
        this._chips = new Map();
        for (const d of this._devices.filter(x => x.paired)) {
            const chip = new St.Label({
                text: `${d.name}${d.online ? '' : ` · ${NOT_REACHABLE}`}`,
                style_class: `flick-chip${d.online ? '' : ' flick-chip-offline'}${target?.id === d.id ? ' flick-chip-target' : ''}`,
            });
            this._chips.set(d.id, chip);
            this._zone.add_child(chip);
        }
        if (!this._chips.size)
            this._zone.add_child(new St.Label({text: 'No paired devices', style_class: 'flick-chip flick-chip-offline'}));
    }

    _showZone(show, highlight = false) {
        if (!this._zone)
            return;
        this._zone.remove_all_transitions();
        if (highlight)
            this._zone.add_style_class_name('flick-zone-hot');
        else
            this._zone.remove_style_class_name('flick-zone-hot');
        if (show) {
            this._zone.show();
            this._zone.ease({opacity: 255, duration: 120, mode: Clutter.AnimationMode.EASE_OUT_QUAD});
        } else {
            this._zone.ease({
                opacity: 0, duration: 300, mode: Clutter.AnimationMode.EASE_IN_QUAD,
                onComplete: () => {
                    this._zone?.hide();
                    if (this._zoneTitle)
                        this._zoneTitle.text = 'Flick to';
                },
            });
        }
    }

    _onHit(ev) {
        const r = this._tracker?.hit({time: ev.time, dx: ev.dx, dy: ev.dy, dt: ev.dt}, this._zoneGeom.vertical);
        this._showZone(true);
        if (r?.flick)
            this.sendSelection('zone', {x: ev.x, y: ev.y, speed: r.speed});
        return r;
    }

    /** Send the dragged item, else the most recent of highlight and clipboard, to the flick target. */
    async sendSelection(origin, at = null) {
        let payload;
        try {
            payload = await this._readPayload();
        } catch (e) {
            console.warn(`Flick: reading the selection failed: ${e.message}`);
            payload = {kind: 'none'};
        }
        return this._deliver(payload, origin, at);
    }

    async _readPayload() {
        const T = Meta.SelectionType;
        if (this._inDrag) {
            const uris = this._testDndUris ?? await this._readFirst(T.SELECTION_DND, FILE_MIMES);
            if (uris)
                return classifyPayload({uris});
        }
        const primaryText = await this._readFirst(T.SELECTION_PRIMARY, TEXT_MIMES);
        const which = pickSelection({
            primaryTime: this._selTimes[T.SELECTION_PRIMARY] ?? 0,
            clipboardTime: this._selTimes[T.SELECTION_CLIPBOARD] ?? 0,
            primaryText,
        });
        if (which === 'primary')
            return classifyPayload({text: primaryText});
        const mimes = this._selection.get_mimetypes(T.SELECTION_CLIPBOARD) ?? [];
        const uris = await this._readFirst(T.SELECTION_CLIPBOARD, FILE_MIMES, mimes);
        let image = null;
        const imgMime = mimes.includes('image/png') ? 'image/png' : mimes.find(m => m.startsWith('image/'));
        if (!uris && imgMime) {
            const bytes = await this._readBytes(T.SELECTION_CLIPBOARD, imgMime);
            if (bytes?.length)
                image = {mime: imgMime, bytes};
        }
        const text = uris || image ? '' : await this._readFirst(T.SELECTION_CLIPBOARD, TEXT_MIMES, mimes);
        return classifyPayload({uris, text, image});
    }

    /** Read the first available of `wanted` mime types from a selection as text. */
    async _readFirst(type, wanted, offered = null) {
        offered ??= this._selection.get_mimetypes(type) ?? [];
        const mime = wanted.find(m => offered.includes(m));
        if (!mime)
            return '';
        const bytes = await this._readBytes(type, mime);
        return bytes ? new TextDecoder().decode(bytes) : '';
    }

    _readBytes(type, mime) {
        return new Promise(resolve => {
            const stream = Gio.MemoryOutputStream.new_resizable();
            this._selection.transfer_async(type, mime, -1, stream, null, (sel, res) => {
                try {
                    sel.transfer_finish(res);
                    stream.close(null);
                    resolve(stream.steal_as_bytes().toArray());
                } catch (e) {
                    resolve(null);
                }
            });
        });
    }

    /** Copied images are written to ~/.cache/flick so flickd can send them as a file. */
    async _saveImage(image) {
        const dir = Gio.File.new_for_path(GLib.build_filenamev([GLib.get_user_cache_dir(), 'flick']));
        try {
            dir.make_directory_with_parents(null);
        } catch (e) {
            if (!e.matches(Gio.IOErrorEnum, Gio.IOErrorEnum.EXISTS))
                throw e;
        }
        const stamp = GLib.DateTime.new_now_local().format('%Y-%m-%d %H.%M.%S');
        const file = dir.get_child(`Copied image ${stamp}.${imageExtension(image.mime)}`);
        await new Promise((resolve, reject) => {
            file.replace_contents_bytes_async(new GLib.Bytes(image.bytes), null, false,
                Gio.FileCreateFlags.REPLACE_DESTINATION, null, (f, res) => {
                    try {
                        f.replace_contents_finish(res);
                        resolve();
                    } catch (e) {
                        reject(e);
                    }
                });
        });
        return file.get_path();
    }

    async _deliver(payload, origin, at) {
        const target = this._target();
        const log = msg => console.log(`Flick: zone ${origin}: ${msg}`);
        if (payload.kind === 'none') {
            this._notify('Nothing to flick', 'Copy or select text, a link, an image or files first, or drag a file and throw it at the edge.');
            log('nothing selected');
            return 'none:empty';
        }
        if (!target || !target.online) {
            this._showZone(true, false);
            this._notify('Flick', target ? `${target.name}: ${NOT_REACHABLE}` : `No paired device: ${NOT_REACHABLE}`);
            log('target not reachable');
            return 'none:not_reachable';
        }
        this._showZone(true, true);
        this._animateThrow(at, target.id);
        try {
            let id;
            if (payload.kind === 'files' || payload.kind === 'image') {
                const paths = payload.kind === 'image' ? [await this._saveImage(payload)]
                    : payload.files.map(u => Gio.File.new_for_uri(u).get_path()).filter(Boolean);
                [id] = await this.proxyCall('SendFiles', paths, target.id);
                this._progress.set(id, {dir: '↑', peer: target.name, done: 0, total: 1});
                this._renderTransfers();
            } else if (payload.kind === 'url') {
                [id] = await this.proxyCall('SendUrl', payload.value, target.id);
            } else {
                [id] = await this.proxyCall('SendText', payload.value, target.id);
            }
            log(`sent ${payload.kind} as ${id.slice(0, 8)}`);
            if (this._zoneTitle)
                this._zoneTitle.text = `→ ${target.name}: ${describePayload(payload)}`;
            if (this._hideTimer)
                GLib.source_remove(this._hideTimer);
            this._hideTimer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, 1800, () => {
                this._hideTimer = 0;
                this._showZone(false);
                return GLib.SOURCE_REMOVE;
            });
            return `sent:${payload.kind}:${id}`;
        } catch (e) {
            const msg = errorMessage(e);
            this._notify('Flick', msg);
            log(`failed: ${msg}`);
            this._showZone(false);
            return `error:${msg}`;
        }
    }

    _animateThrow(at, targetId) {
        const chip = this._chips?.get(targetId);
        if (!chip || !this._zone)
            return;
        const [cx, cy] = chip.get_transformed_position();
        const [cw, ch] = chip.get_transformed_size();
        const to = {x: cx + cw / 2, y: cy + ch / 2};
        const [px, py] = global.get_pointer();
        const from = at ? {x: at.x, y: at.y} : {x: px, y: py};
        const anim = this._gesture.animation ?? {};
        const duration = anim.arc_duration_ms ?? 420;
        const lift = anim.arc_height_ratio ?? 0.28;
        const reduce = !St.Settings.get().enable_animations;

        // The chip can be rebuilt (device list refresh) while the throw is in flight.
        let alive = true;
        chip.connect('destroy', () => {
            alive = false;
        });
        const pulse = () => {
            if (!alive)
                return;
            chip.add_style_class_name('flick-chip-landed');
            this._pulseTimer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, anim.landing_pulse_ms ?? 180, () => {
                this._pulseTimer = 0;
                if (alive)
                    chip.remove_style_class_name('flick-chip-landed');
                return GLib.SOURCE_REMOVE;
            });
        };
        if (reduce || from.x === undefined) {
            pulse();
            return;
        }
        // Head plus a short trail of fading sparks along a quadratic arc.
        const n = Math.max(4, Math.min(anim.trail_length ?? 14, 16));
        const sparks = [];
        for (let i = 0; i < n; i++) {
            const s = new St.Widget({style_class: i === 0 ? 'flick-comet' : 'flick-spark', reactive: false});
            s.opacity = Math.round(255 * (1 - i / n));
            const size = i === 0 ? 14 : Math.max(4, 10 - i * 0.5);
            s.set_size(size, size);
            Main.layoutManager.uiGroup.add_child(s);
            sparks.push(s);
        }
        const timeline = new Clutter.Timeline({actor: Main.layoutManager.uiGroup, duration});
        timeline.connect('new-frame', () => {
            const t = timeline.get_progress();
            sparks.forEach((s, i) => {
                const tt = Math.max(0, t - i * 0.025);
                const p = arcPoint(from, to, lift, tt);
                s.set_position(p.x - s.width / 2, p.y - s.height / 2);
            });
        });
        timeline.connect('completed', () => {
            sparks.forEach(s => s.destroy());
            pulse();
        });
        timeline.set_progress_mode(Clutter.AnimationMode.EASE_OUT_CUBIC);
        timeline.start();
    }

    // ------------------------------------------------------------------ drag highlight
    _setupDnd() {
        this._dnd = global.backend.get_dnd();
        const edgeNear = (x, y) => {
            const g = this._zoneGeom;
            if (!g || !this.settings.get_boolean('zone-enabled'))
                return false;
            const d = this._gesture.desktop_zone?.highlight_distance_px ?? 48;
            return g.vertical ? x >= g.x1 - d : y <= g.y1 + d;
        };
        this._dragTracker = new ZoneTracker(this._gesture.desktop_zone ?? {});
        this._dndIds = [
            this._dnd.connect('dnd-position-change', (_d, x, y) => {
                this._inDrag = true;
                this._dragOver(edgeNear(x, y));
                this._dragStep(x, y);
            }),
            this._dnd.connect('dnd-leave', () => {
                this._inDrag = false;
                this._dragLast = null;
                this._dragTracker.reset();
                this._dragOver(false);
            }),
        ];
    }

    /** While a file is dragged, a fast throw into the edge sends it (same thresholds as the zone). */
    _dragStep(x, y) {
        const g = this._zoneGeom;
        if (!g || !this.settings.get_boolean('zone-enabled'))
            return;
        const now = GLib.get_monotonic_time() / 1000;
        const last = this._dragLast;
        this._dragLast = {x, y, t: now};
        if (!last)
            return;
        const toward = g.vertical ? x - last.x : last.y - y; // positive = toward the edge
        const along = g.vertical ? y - last.y : x - last.x;
        const atEdge = g.vertical ? x >= g.x1 - 2 : y <= g.y1 + 2;
        const r = this._dragTracker.hit({time: now, dx: g.vertical ? Math.max(toward, 0) : along,
            dy: g.vertical ? along : Math.max(toward, 0), dt: now - last.t}, g.vertical, atEdge);
        if (r?.flick)
            this.sendSelection('drag', {x, y, speed: r.speed});
    }

    _dragOver(over) {
        if (over === this._dragging)
            return;
        this._dragging = over;
        this._showZone(over, over);
        if (over) {
            for (const [id, chip] of this._chips ?? []) {
                if (this._devices.find(d => d.id === id)?.online)
                    chip.add_style_class_name('flick-chip-drop');
            }
        } else {
            for (const chip of this._chips?.values() ?? [])
                chip.remove_style_class_name('flick-chip-drop');
        }
    }

    // ------------------------------------------------------------------ test hook (nested shell only)
    _exportTestInterface() {
        const impl = {
            SimulateFlick: (speed, angle) => {
                // Synthesize barrier hits at the given speed and angle over the sample window.
                const g = this._zoneGeom;
                if (!g || !this._tracker)
                    return 'none:zone_disabled';
                this._tracker.reset(); // each simulated push is a separate gesture
                const rad = (angle * Math.PI) / 180;
                const dt = 8;
                const step = (speed * dt) / 1000;
                let r = null;
                const t0 = GLib.get_monotonic_time() / 1000 + 100000;
                const y = g.vertical ? (g.y1 + g.y2) / 2 : g.y1;
                const x = g.vertical ? g.x1 - 1 : (g.x1 + g.x2) / 2;
                for (let i = 1; i <= 12 && !r?.flick; i++) {
                    const across = step * Math.cos(rad), along = step * Math.sin(rad);
                    r = this._tracker.hit({time: t0 + i * dt, dx: g.vertical ? across : along, dy: g.vertical ? along : -across, dt}, g.vertical);
                }
                if (!r?.flick)
                    return 'none:below_threshold';
                console.log(`Flick: zone test: flick speed=${Math.round(r.speed)} angle=${r.angle.toFixed(1)} travel=${Math.round(r.travel)}`);
                this._testLast = 'pending';
                this.sendSelection('test', {x, y, speed}).then(res => {
                    this._testLast = res;
                });
                return 'flick';
            },
            SimulateDragOver: over => {
                this._dragOver(over);
                return JSON.stringify({zoneVisible: !!this._zone?.visible, highlighted: [...(this._chips ?? new Map()).entries()]
                    .filter(([, c]) => c.has_style_class_name('flick-chip-drop')).map(([id]) => id)});
            },
            SetClipboard: text => {
                St.Clipboard.get_default().set_text(St.ClipboardType.CLIPBOARD, text);
            },
            SetPrimary: text => {
                St.Clipboard.get_default().set_text(St.ClipboardType.PRIMARY, text);
            },
            SetClipboardImage: b64 => {
                const bytes = GLib.base64_decode(b64);
                St.Clipboard.get_default().set_content(St.ClipboardType.CLIPBOARD, 'image/png', new GLib.Bytes(bytes));
            },
            SimulateDragThrow: uris => {
                // Same path as a real drag: _inDrag set, payload from the drag selection, sent on flick.
                this._inDrag = true;
                this._testDndUris = uris;
                this._testLast = 'pending';
                this.sendSelection('drag-test').then(res => {
                    this._testLast = res;
                    this._inDrag = false;
                    this._testDndUris = null;
                });
                return 'flick';
            },
            LastResult: () => this._testLast ?? '',
            SetClipboardUris: uris => {
                const clip = St.Clipboard.get_default();
                clip.set_content(St.ClipboardType.CLIPBOARD, 'text/uri-list', new GLib.Bytes(new TextEncoder().encode(uris)));
            },
            CodeLabelEllipsized: () => {
                const ind = this._indicator;
                ind.showCode('324012', 'Type this on the other device · 120s · 192.168.1.37:35807');
                ind.menu.open(false);
                ind._code.label.get_preferred_width(-1); // force layout
                const ellipsized = ind._code.label.clutter_text.get_layout().is_ellipsized() ||
                    ind._codeHint.label.clutter_text.get_layout().is_ellipsized();
                const text = ind._code.label.clutter_text.get_layout().get_text();
                ind.menu.close(false);
                ind.showCode(null);
                return JSON.stringify({ellipsized, text});
            },
            GetState: () => JSON.stringify({
                daemon: !!this._proxy?.g_name_owner, devices: this._devices, target: this._target()?.id ?? null,
                zone: this._zoneGeom ? {x1: this._zoneGeom.x1, y1: this._zoneGeom.y1, x2: this._zoneGeom.x2, y2: this._zoneGeom.y2} : null,
                barrier: !!this._barrier, last: this._testLast ?? null,
            }),
        };
        this._testExport = Gio.DBusExportedObject.wrapJSObject(TEST_IFACE, impl);
        this._testExport.export(Gio.DBus.session, '/org/flick/ExtensionTest');
        this._testName = Gio.bus_own_name_on_connection(Gio.DBus.session, 'org.flick.ExtensionTest',
            Gio.BusNameOwnerFlags.NONE, null, null);
        console.log('Flick: test interface exported');
    }
}
