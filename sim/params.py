"""Pass targets, sourced limits and assumptions. Written before the first run.
Tune DESIGN values (in rf.py / crowd.py) to pass; never change this file to make a run pass."""

# ---- pass targets
FADE_MARGIN_DB = 10            # median received power must beat sensitivity by this much
COVERAGE = 0.90                # share of the crowd strip where a phone can reach a node with that margin
SOS_OK, SOS_WITHIN_S = 1.0, 10
TEXT_OK, TEXT_WITHIN_S = 0.99, 60
NOTE_OK, NOTE_WITHIN_S = 0.99, 120
NODE_QUEUE_MB = 256

# ---- sourced
# G.S.R. 853(E) 10 Dec 2021, Table III (865-868 MHz wideband data): 25 mW e.r.p., bandwidth <= 1 MHz,
# duty cycle <= 10 % for network access points, <= 2.8 % otherwise. e.r.p. + 2.15 dB = e.i.r.p.
HALOW_EIRP = 13.98 + 2.15
HALOW_DUTY = 0.10
# Morse Micro MM6108 data sheet, 1 MHz: MCS -> (PHY Mbit/s, sensitivity dBm at 10 % packet errors)
HALOW = {"10": (0.17, -107), "0": (0.33, -105), "1": (0.67, -102), "2": (1.0, -99), "3": (1.3, -96),
         "4": (2.0, -93), "5": (2.7, -89), "6": (3.0, -88), "7": (3.3, -87)}
# G.S.R. 1048(E) 22 Oct 2018: 5725-5875 MHz (7 channels of 20 MHz) and access points in 5150-5250 MHz (4 more),
# 30 dBm conducted + 6 dBi, outdoor allowed.
# G.S.R. 45(E) 2005: 2.4 GHz, 1 W conducted, 4 W radiated.
WIFI5_EIRP_MAX = 36
# IEEE 802.11n minimum required sensitivity, 20 MHz, 1 stream (real radios are several dB better)
WIFI20 = {"0": (6.5, -82), "1": (13, -79), "2": (19.5, -77), "3": (26, -74), "4": (39, -70),
          "5": (52, -66), "6": (58.5, -65), "7": (65, -64)}

# ---- ASSUMED: no source, replace with measurements
WIFI5_EIRP = 33                # 27 dBm radio + 6 dBi antenna, 3 dB under the limit
NODE_RX_GAIN = {"halow": 2, "wifi5": 6, "wifi24": 6}
PHONE_EIRP_24 = 15             # dBm
BODY_LOSS = 5                  # dB, phone in hand
CROWD_LOSS = 15                # dB, packed people around the phone (pasted plan: 15-20)
INDOOR_LOSS = 12               # dB, phone inside a flooded house
PHONES_PER_NODE = 10_000       # app users per 250 m of bank (pasted plan: one node every 200-250 m)
TEXT_PER_PHONE_S = 1 / 600     # one text every 10 min
NOTE_PER_PHONE_S = 1 / 3600    # one 5 s voice note an hour
SOS_PER_NODE_S = 1 / 60
TEXT_BYTES, NOTE_BYTES = 1000, 6000   # app packets as sent today (JSON + base64)
BLE_SESSION_S = (3.0, 4.0)     # README phone test: ~3 s to connect, < 1 s to exchange (was 0.5-2 until the audit)
BLE_SESSIONS_PER_RADIO = 7
PHONE_HOP_S = (0.5, 2.0)       # one relay step between phones that are already connected, as the app keeps them
HOP_LOSS = 0.10                # data sheet sensitivity point; retried by the radio
MAC_OVERHEAD_S = {"halow": 0.004, "wifi5": 0.0003}   # preamble, contention, ACK per frame
