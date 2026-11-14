# Setup

Everything installs per user. Nothing needs sudo on a machine that passes preflight.

## Each Ubuntu machine

Get the repository onto the machine, for example from the laptop with a bundle:

```bash
git -C ~/flick bundle create ~/flick.bundle --all
```

Copy `~/flick.bundle` to the other machine (USB stick or `scp`), then on that machine:

```bash
git clone ~/flick.bundle ~/flick
```

Then on every Ubuntu machine:

```bash
cd ~/flick && scripts/preflight.sh
```

```bash
cd ~/flick && scripts/install_daemon.sh
```

```bash
cd ~/flick && scripts/install_extension.sh --enable
```

Log out and back in so GNOME Shell loads the extension. Check that the daemon is up:

```bash
flickd status
```

If preflight reports a MISSING item that needs a system package, it prints the exact `sudo apt install` line.
Nothing else needs root.

### Pair two Ubuntu machines

On the first machine (it shows the code):

```bash
flickd pair
```

On the second machine, using the code and the first machine's name, or the address `flickd pair` printed:

```bash
flickd pair --code 123456 --to my-laptop
```

Or use **Pair new device** in the top-bar menu on the first machine to show the code.

## Phone

1. Turn on USB debugging and connect the phone. Accept the "Allow USB debugging" prompt.
2. Install with `scripts/adb_install.sh`, which only installs `org.flick.android`.
3. Open Flick, allow **Nearby devices** (and notifications if you want them), tap **Pair a desktop**,
   pick the desktop, and type the code the desktop shows.

If Nearby devices is denied, Flick cannot find or reach desktops. The app explains this and links to
Settings › Apps › Flick › Permissions.

## Uninstall

```bash
scripts/install_daemon.sh --uninstall
```

```bash
gnome-extensions uninstall flick@local
```

```bash
adb uninstall org.flick.android
```

Pairings stay in the keyring (`seahorse` lists them under "Flick paired device") until you run
`flickd forget NAME` or remove them there.
