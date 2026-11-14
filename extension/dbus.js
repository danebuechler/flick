import Gio from 'gi://Gio';

const IFACE = `
<node>
  <interface name="org.flick.Daemon">
    <method name="ListDevices"><arg type="s" direction="out"/></method>
    <method name="SendFiles"><arg type="as" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="out"/></method>
    <method name="SendText"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="out"/></method>
    <method name="SendUrl"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="out"/></method>
    <method name="StartPairing"><arg type="s" direction="out"/></method>
    <method name="ForgetDevice"><arg type="s" direction="in"/><arg type="b" direction="out"/></method>
    <method name="AcceptOffer"><arg type="s" direction="in"/></method>
    <method name="DeclineOffer"><arg type="s" direction="in"/></method>
    <method name="CancelTransfer"><arg type="s" direction="in"/><arg type="b" direction="out"/></method>
    <method name="GetStatus"><arg type="s" direction="out"/></method>
    <method name="ListTransfers"><arg type="s" direction="out"/></method>
    <signal name="DeviceOnline"><arg type="s"/><arg type="s"/></signal>
    <signal name="DeviceOffline"><arg type="s"/></signal>
    <signal name="TransferProgress"><arg type="s"/><arg type="s"/><arg type="t"/><arg type="t"/></signal>
    <signal name="IncomingOffer"><arg type="s"/><arg type="s"/><arg type="s"/><arg type="u"/><arg type="t"/><arg type="s"/></signal>
    <signal name="IncomingText"><arg type="s"/><arg type="s"/><arg type="s"/><arg type="s"/></signal>
    <signal name="TransferDone"><arg type="s"/><arg type="s"/><arg type="b"/><arg type="s"/></signal>
    <signal name="PairingFinished"><arg type="s"/><arg type="s"/><arg type="b"/></signal>
    <signal name="Error"><arg type="s"/><arg type="s"/></signal>
  </interface>
</node>`;

export const FlickProxy = Gio.DBusProxy.makeProxyWrapper(IFACE);

export const TEST_IFACE = `
<node>
  <interface name="org.flick.ExtensionTest">
    <method name="SimulateFlick">
      <arg type="d" name="speed" direction="in"/>
      <arg type="d" name="angle" direction="in"/>
      <arg type="s" name="result" direction="out"/>
    </method>
    <method name="SimulateDragOver"><arg type="b" name="over" direction="in"/><arg type="s" name="result" direction="out"/></method>
    <method name="SetClipboard"><arg type="s" name="text" direction="in"/></method>
    <method name="SetClipboardUris"><arg type="s" name="uris" direction="in"/></method>
    <method name="SetPrimary"><arg type="s" name="text" direction="in"/></method>
    <method name="SetClipboardImage"><arg type="s" name="png_base64" direction="in"/></method>
    <method name="SimulateDragThrow"><arg type="s" name="uris" direction="in"/><arg type="s" name="result" direction="out"/></method>
    <method name="LastResult"><arg type="s" name="result" direction="out"/></method>
    <method name="CodeLabelEllipsized"><arg type="s" name="result" direction="out"/></method>
    <method name="GetState"><arg type="s" name="state" direction="out"/></method>
  </interface>
</node>`;

/** Strip D-Bus remote error prefixes for display. */
export function errorMessage(e) {
    if (e instanceof Gio.DBusError || e?.message) {
        Gio.DBusError.strip_remote_error(e);
        return e.message;
    }
    return String(e);
}
