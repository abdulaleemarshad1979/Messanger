# Phone to relay over Bluetooth, without connecting

Phones and relays only advertise and scan. Every advert carries one item as service data under UUID `0xFFF0`.
Integers are little endian. `tag` is HMAC-SHA256 with the network key over every byte before it, cut to the size shown.
The byte layout of a frame is defined in `relay/core/packet.h`; the app must match it.

| First byte | Item | Bytes | Direction |
|---|---|---|---|
| `0x1_` | Whole frame (SOS, TEXT, ACK), in one extended advert | up to 240 | both |
| `0x5B` | SOS: phone(4) time(2) lat(3) lon(3) flags(1) tag(6) | 20 | phone to relay |
| `0x5C` | SOS confirm: phone(4) time(2) tag(6) | 13 | relay to phone |
| `0x5D` | Piece of a frame: key(4) index count data(up to 17) | up to 24 | both |
| `0x5E` | Presence: phone(4) time(4) flags(1, bit 0 = admin) tag(6) | 16 | phone to relay |
| `0x5F` | Frame confirm: frame id(8) tag(6) | 15 | relay to phone |

## Rules

- **Presence**: a logged-in phone advertises it all the time at a slow interval (about 5 s) and refreshes the time every 5 minutes.
  A relay forgets a phone after 60 s of silence and rejects a presence older than 30 minutes. Without it a phone gets no messages.
- **Sending a frame**: one extended advert at the 100 ms interval; phones without extended advertising rotate the pieces.
  Stop at the frame confirm. With none after 5 s, pause (10 s, doubling to 60 s, with some randomness) and try again until the frame's time to live ends.
  After a frame confirm, wait 60 s for the end-to-end ACK before sending again, with `attempt` raised by one: a relay only
  absorbs a repeat of the same attempt, so this is what gets the message delivered, and acknowledged, once more after a lost ACK.
- **Order**: SOS first, then ACK, then TEXT. One at a time. An SOS interrupts a text.
- **Frame confirm**: sent for every TEXT or ACK frame the relay has accepted, also when it is a repeat. Not sent when the relay has no room.
- **Delivery**: the relay advertises a frame for a phone near it. The phone answers a TEXT or SOS with an ACK frame whose payload is the id (8).
  A repeat is acknowledged again but shown once.
- **Ids**: TEXT id = first 8 bytes of the packet UUID, so the copy that came through nearby phones is recognised.
  The id of a 20-byte SOS = bytes 8 to 15 of the full HMAC of its first 14 bytes, so the phone can recognise the admin's ACK.
- **TEXT payload**: name length(1) name(UTF-8, up to 16) text(UTF-8). Frame up to 240 bytes, so the text gets what is left.
  A text to or from an admin is that payload encrypted (`Crypto.lockFor`, aad `relay:<id>`), 120 bytes longer. Its first
  byte is above 16. One that no longer fits is not sent over relays.
- **Receiver**: `0xFFFFFFFF` = any admin, otherwise the phone id (the 6 hex digits of the device id).

## Privacy

Texts to and from admins are encrypted end to end. The SOS advert is not encrypted and carries no position (the app
leaves the flag unset). Texts between users are not encrypted. Tags use one shared key, so anyone holding the APK can
forge a message: give each device its own key before public use.
