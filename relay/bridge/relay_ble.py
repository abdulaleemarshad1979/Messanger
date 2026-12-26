#!/usr/bin/python3
"""A PC as a real Nerv SOS relay over Bluetooth (BlueZ), plus one virtual phone for tests. Build: ./bridge/build.sh
  relay_ble.py [--key HEX] [--seconds 60] [--admin] [--me ABCDEF] [--say "text" --to 57571E|admin [--count N]] [--sos] [--mute]
The virtual phone (--me, an admin with --admin) prints what it gets and acknowledges it, unless --mute.
--sos: once a real admin phone is heard, the virtual phone stops being admin and sends one test SOS."""
import argparse, hashlib, hmac, os, struct, subprocess, time, dbus, dbus.service, dbus.mainloop.glib
from gi.repository import GLib
p = argparse.ArgumentParser()
p.add_argument('--key', default=b'nervtech-prototype-shared-key-v1'.hex()); p.add_argument('--seconds', type=int, default=60)
p.add_argument('--me', default='ABCDEF'); p.add_argument('--admin', action='store_true'); p.add_argument('--mute', action='store_true')
p.add_argument('--sos', action='store_true'); p.add_argument('--say'); p.add_argument('--to'); p.add_argument('--count', type=int, default=1)
a = p.parse_args()
KEY = bytes.fromhex(a.key); ME = int(a.me, 16); ANY = 0xFFFFFFFF
UUID = '0000fff0-0000-1000-8000-00805f9b34fb'
dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
bus = dbus.SystemBus(); HCI = '/org/bluez/hci0'
adapter = dbus.Interface(bus.get_object('org.bluez', HCI), 'org.bluez.Adapter1')
manager = dbus.Interface(bus.get_object('org.bluez', HCI), 'org.bluez.LEAdvertisingManager1')
loop = GLib.MainLoop(); t0 = time.time()
def log(*x): print(f'{time.time()-t0:7.2f}', *x, flush=True)
def tag(b, n): return hmac.new(KEY, b, hashlib.sha256).digest()[:n]
core = subprocess.Popen([os.path.join(os.path.dirname(os.path.abspath(__file__)), '../out/bridge'), a.key], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
os.set_blocking(core.stdout.fileno(), False)
def feed(b): core.stdin.write(b.hex().encode() + b'\n'); core.stdin.flush()

def frame(kind, to, payload, fid=None):
    b = struct.pack('<BBBBB8sIII', 0x10 | kind << 1, 6, 0, 0, 0, fid or os.urandom(8), ME, to, int(time.time())) + payload
    return b + tag(b, 8)
def show(b):
    """One readable line for an advert or frame."""
    if b[0] >> 4 != 1: return {0x5B: 'SOS advert', 0x5C: 'SOS confirm', 0x5D: 'piece', 0x5E: 'presence', 0x5F: 'frame confirm'}.get(b[0], 'unknown') + f' {len(b)} B'
    kind, o = (b[0] >> 1) & 7, 33 if b[0] & 1 else 25
    snd, rcv, body = *struct.unpack_from('<II', b, 13), b[o:-8]
    s = {1: 'SOS', 2: 'TEXT', 3: 'ACK', 4: 'VOICE'}.get(kind, kind)
    more = repr(body[1+body[0]:].decode('utf8', 'replace')) if kind == 2 and body else body.hex()
    return f"{s} id {b[5:13].hex()} {snd:06X}->{'admin' if rcv == ANY else format(rcv, '06X')} attempt {b[1]>>4} {len(b)} B {more}"

class Adv(dbus.service.Object):
    n = 0
    def __init__(self, data):
        Adv.n += 1; self.data = data; self.path = f'/nerv/adv{Adv.n}'
        super().__init__(bus, self.path)
    @dbus.service.method('org.freedesktop.DBus.Properties', in_signature='s', out_signature='a{sv}')
    def GetAll(self, _):
        d = {'Type': 'broadcast', 'ServiceData': dbus.Dictionary({UUID: dbus.Array(self.data, signature='y')}, signature='sv'),
             'MinInterval': dbus.UInt32(100), 'MaxInterval': dbus.UInt32(120)}
        if len(self.data) > 24: d['SecondaryChannel'] = '1M'      # extended advert
        return d
    @dbus.service.method('org.bluez.LEAdvertisement1')
    def Release(self): pass
def advertise(data, secs=2):
    adv = Adv(data)
    def off():
        try: manager.UnregisterAdvertisement(adv.path)
        except dbus.DBusException: pass
        adv.remove_from_connection(); return False
    manager.RegisterAdvertisement(adv.path, dbus.Dictionary({}, signature='sv'), reply_handler=lambda: None, error_handler=lambda e: log('ADVERT ERROR', e))
    GLib.timeout_add(int(secs * 1000), off)

last = {}
def heard(props):
    b = bytes((props.get('ServiceData') or {}).get(UUID, b''))
    if not b: return
    if b not in last or b[0] not in (0x5D, 0x5E): 
        if time.time() - last.get(b, 0) > 3: log('heard   ', show(b))
    last[b] = time.time()
    feed(b)
    if a.sos and b[0] == 0x5E and b[9] & 1:                # an admin phone is here: become a user and send it one test SOS
        a.sos = a.admin = False; log('admin phone seen'); presence(); GLib.timeout_add_seconds(4, sos)
bus.add_signal_receiver(lambda _, i: heard(i.get('org.bluez.Device1', {})), 'InterfacesAdded', 'org.freedesktop.DBus.ObjectManager', 'org.bluez')
bus.add_signal_receiver(lambda i, ch, _: heard(ch), 'PropertiesChanged', 'org.freedesktop.DBus.Properties', 'org.bluez', arg0='org.bluez.Device1')

buf = b''
def delivered(*_):
    global buf
    buf += core.stdout.read() or b''
    while b'\n' in buf:
        line, buf = buf.split(b'\n', 1)
        phone, b = int(line[:8], 16), bytes.fromhex(line[9:].decode())
        if phone == ME or (phone == ANY and a.admin):
            log('VIRTUAL ', show(b))
            if b[0] >> 4 == 1 and (b[0] >> 1) & 7 in (1, 2) and not a.mute:
                feed(frame(3, struct.unpack_from('<I', b, 13)[0], b[5:13]))
        if phone != ME:
            log('on air  ', show(b)); advertise(b)
    return True
GLib.io_add_watch(core.stdout.fileno(), GLib.IO_IN, delivered)
def presence():
    b = struct.pack('<BIIB', 0x5E, ME, int(time.time()), int(a.admin)); feed(b + tag(b, 6)); return True
presence(); GLib.timeout_add_seconds(20, presence)
said = 0
def say():
    global said
    said += 1
    text = a.say + (f' {said}' if a.count > 1 else '')
    f = frame(2, ANY if a.to == 'admin' else int(a.to, 16), bytes([6]) + b'laptop' + text.encode()); log('sending ', show(f)); feed(f)
    return said < a.count
def sos():
    lat, lon = 17006635, 81766807                          # relay 4 at Pushkar Ghat
    b = struct.pack('<BIH', 0x5B, ME, int(time.time()) & 0xFFFF) + ((lat + 90_000000) * 0xFFFFFF // 180_000000).to_bytes(3, 'little') \
        + ((lon + 180_000000) * 0xFFFFFF // 360_000000).to_bytes(3, 'little') + b'\1'
    b += tag(b, 6); log('sending ', show(b), 'id', hmac.new(KEY, b[:14], hashlib.sha256).digest()[8:16].hex()); feed(b); return False
if a.say and a.to: GLib.timeout_add_seconds(4, say)
adapter.SetDiscoveryFilter({'Transport': 'le', 'DuplicateData': True}); adapter.StartDiscovery()
log(f'relay 5 up, virtual phone {a.me}', 'admin' if a.admin else 'user')
GLib.timeout_add_seconds(a.seconds, loop.quit)
try: loop.run()
finally: core.kill(); adapter.StopDiscovery()
