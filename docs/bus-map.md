# Tata Tiago EV (2024): CAN messages decoded

What the CAN Link app reads from the car, and where it sits. Found in December 2026 by doing each action on one
car (Tiago EV, 24 kWh Long Range, 2024) and watching the bus through a Hiworld CAN adapter
(H1H2TA010A-221229) on the stereo's harness. Other years, variants and markets may differ.

Notation: the message number in hex, the byte (0 first) and the bit (7 the highest). "Confirmed" means the action
was repeated, or the value agreed with the instrument cluster. "Candidate" means it was seen once or inferred from
recordings, and the unit may be rough.

## Body and controls

| Signal | Where | Values | Status |
|---|---|---|---|
| Locked | 2D2 byte 6 bit 5 | 0 locked, 1 unlocked | confirmed |
| Brake pedal (lamp switch) | 2D2 byte 2 bit 7 | 1 pressed | confirmed |
| Brake pressure | 244 bytes 4-5 | 0 released, about 850 on a firm press, 1008 with the pedal pushed as hard as it goes (steps of 16; 1008 is also the most the field holds) | confirmed |
| Park / position lamps | 2D2 byte 1 bit 0 | 1 on | confirmed |
| Indicators | 2D2 byte 1 | 0x10 right, 0x80 left, both = hazard | candidate (taken from the adapter's own program, not tried on purpose) |
| Low beam | 2E2 byte 0 bit 7 | 1 on (by the knob's AUTO position or by hand) | confirmed |
| Lamps lit by AUTO | 2D0 byte 3 bit 7 | 1 while the knob's AUTO position has lit the lamps; bit 1 of the same byte is set with any of park, low beam or AUTO | confirmed |
| High beam | 2D2 byte 5 bit 4 (the stalk: pushed, or pulled for a flash); 3B2 byte 4 bit 1 (the lamp, about 0.25 s later) | 1 on | confirmed |
| Rear demister | 2D2 byte 1 bit 1 | 1 on | candidate |
| Daytime running lamps lit | 3B2 byte 4 bit 4 | 1 lit | confirmed |
| Doors | 3B2 bytes 0-1 | byte 0: 0x10 front left, 0x80 front right; byte 1: 0x08 rear left, 0x01 rear right, 0x80 boot; 1 = open | confirmed |
| Gear selector | 286 byte 4 | 8 R, 1 N, 2 D, 7 S | confirmed |
| Reverse really engaged | 2D0 byte 1 bit 6 | 1 engaged | confirmed |
| Drive engaged | 244 byte 0 bit 6 | 1 in D or R | candidate |
| Handbrake | 2B5 byte 2 bit 3 | 1 pulled | confirmed |
| Driver's belt | 103 byte 3, low two bits | 0 fastened, 3 not | confirmed |
| Passenger unbelted | 103 byte 3 bit 2 | 1 seat occupied, belt not fastened | confirmed |
| Steering wheel angle | 0C0 bytes 0-1 | low byte first, signed; 0.1 degree of the steering wheel a step, positive = to the left | confirmed |
| Accelerator pedal | 106 byte 3 | 0 released to 200 floored (half of it is the percent) | confirmed |
| Ready to drive | 106 bytes 0-1 | 0x0C80 while READY, 0 otherwise (also 0 with ignition on while charging) | confirmed |
| Rear parking sensors | 2C8 bytes 0, 1 | distance in cm (25 to 120 seen; 255 = nothing in reach), one byte a sensor | distance confirmed against a tape measure; which byte is which side not checked |
| Parking sensors active | 2C6 byte 3 bit 1 | 1 measuring (on entering R or D, off above about 11 km/h) | candidate |

The daytime running lamps come on by themselves after a start. Flicking the park-lamp switch on twice
(off-on-off-on-off) turns them off by hand until the key is taken out; the same again turns them on. They also go out
while the parking lamps or headlamps are on.

## Wheels and movement

| Signal | Where | Values | Status |
|---|---|---|---|
| Wheel speeds | 174 | four 12-bit values: front left, front right, rear left, rear right; turns a minute of the wheel. One turn a minute = 0.108 km/h on 175/65 R14 tyres | confirmed |
| Wheel pulse counters | 290 | four 10-bit counters, on the bus rear right first; 86 pulses a wheel turn (about 21 mm of road each); they count up whichever way the car rolls | confirmed |
| Standstill | 295 byte 4 bit 7 | on below about 1 km/h, off above about 3 | candidate |
| Metres driven | 176 bytes 0-1 | about 1.01 m a step; runs on across switch-off, reset now and then | candidate |
| Vertical acceleration | 2DA bytes 4-5 | big-endian, about 1 mg a step (960 at rest) | candidate |
| Turning rate | 2DB bytes 5-6 | big-endian, signed; about 0.021 degrees a second a step, about -15 at rest, positive = turning left | candidate (in bends it explains the left/right wheel difference to within 5 %) |
| Odometer | 4FA bytes 3-5 | km | confirmed |

## Drive and battery

| Signal | Where | Values | Status |
|---|---|---|---|
| Charge | 245 byte 5 | not in proportion to the cluster's percent; see below | confirmed |
| Range left | 2B7 | (byte 4 << 2 \| byte 5 >> 6) km, as the cluster shows | confirmed |
| Pack voltage | 243 | ((byte 4 & 0x3F) << 8 \| byte 5) x 0.05 V | confirmed |
| Power drawn by the drive | 248 | (byte 0 << 4 \| byte 1 >> 4), about 33 W a step (the A/C is not in it) | candidate |
| Power taken back (regen) | 243 | (byte 3 << 2 \| byte 4 >> 6), about 115 W a step | candidate |
| Motor torque | 113 bytes 2-3 | big-endian minus 32768; + driving, - taking back | candidate |
| Energy use, trip A / B | 246 byte 3 / byte 7 | Wh/km, as the cluster | confirmed |
| Battery temperature | 243 byte 1 | minus 40, °C | candidate |
| Motor or coolant temperature | 2D4 byte 6 | rises driving, falls standing; unit unknown | candidate |
| 12 V battery | 2D0 byte 0 | / 10 = volts | candidate |

Charge: five cluster readings fit `percent = 0.0010977 x² + 0.578379 x - 1.815005` for x (245 byte 5) from 45 to
111 (all five give the cluster's figure: 45→26, 51→31, 60→37, 85→55, 111→76). A sixth, 140→97, lies below that
curve carried on, so above 111 the app uses a straight line from the curve's value there (75.9) to 97 at 140; below
45 a straight line of 0.75 percent a count. Readings nearer empty would make it surer. The value flickers by one
count.

## The four wheels against each other

A tyre that loses air rolls on a smaller radius and turns more for the same road, so the wheels' pulse counts
against each other show it. Over each kilometre driven at 20-90 km/h the app compares left with right on each axle,
front with rear, and one diagonal with the other, and takes out what bends (from the turning rate) and the motor's
pull (front-wheel slip, from the torque) add. On this car, with the tyres in order, what is left over varies by
0.014 % (diagonals) to 0.035 % (front against rear) from one kilometre to the next. How far a real loss of air moves
the figures has not been measured, so the app only keeps the record (`TyreWatch.kt`) and warns of nothing.

## Climate and outside

| Signal | Where | Values | Status |
|---|---|---|---|
| A/C compressor running | 244 byte 2 bit 7 | 1 running | candidate |
| A/C compressor power | 248 | (byte 4 << 4 \| byte 5 >> 4), roughly 5 W a step | candidate |
| Cabin temperature | 2CB byte 0 | / 2 - 40 °C | candidate |
| Evaporator temperature | 2CB byte 4 | / 2 - 40 °C (about 8.5 °C with the compressor running) | candidate |
| Outside temperature | 4FC byte 5 | minus 40, °C | confirmed |
| Car's clock | 3C0 | hours, minutes, seconds, day, month | confirmed |

The climate panel's own state (temperature setting, fan step, air direction, AC, auto, recirculation, demisters) is
reported by the Hiworld adapter itself in its own message type 31; see `Car.kt` in CAN Link.

## Not found

No tyre pressures (the car has no TPMS). Power windows, wipers, horn and the cabin lamp were not found in
the recordings so far.
