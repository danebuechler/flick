// gjs -m extension/tests/syntax_check.js
// Parses every extension module. Shell-only imports (resource:///org/gnome/shell/...) cannot be
// resolved outside gnome-shell; an ImportError for those means the file itself parsed fine.
import GLib from 'gi://GLib';
const here = GLib.path_get_dirname(GLib.filename_from_uri(import.meta.url)[0]);
const files = ['zone.js', 'dbus.js', 'extension.js'];
let bad = 0;
for (const f of files) {
    const uri = GLib.filename_to_uri(`${here}/../${f}`, null);
    try {
        await import(uri);
        print(`ok   ${f} (parsed and loaded)`);
    } catch (e) {
        const shellOnly = /resource:\/\/\/org\/gnome\/shell|Module not found/.test(String(e)) && !(e instanceof SyntaxError);
        if (shellOnly) {
            print(`ok   ${f} (parsed; shell-only imports not resolvable outside gnome-shell)`);
        } else {
            bad++;
            print(`FAIL ${f}: ${e}`);
        }
    }
}
const meta = JSON.parse(new TextDecoder().decode(GLib.file_get_contents(`${here}/../metadata.json`)[1]));
for (const k of ['uuid', 'name', 'description', 'shell-version']) {
    if (!(k in meta)) {
        bad++;
        print(`FAIL metadata.json: missing ${k}`);
    }
}
if (meta.uuid !== 'flick@local' || !Array.isArray(meta['shell-version'])) {
    bad++;
    print('FAIL metadata.json: uuid or shell-version');
} else {
    print(`ok   metadata.json (uuid ${meta.uuid}, shell ${meta['shell-version'].join(', ')})`);
}
if (bad)
    imports.system.exit(1);
