# Tata Tiago EV (2024): CAN messages decoded

What the CAN Link app reads from the car, and where it sits. Found in December 2026 by doing each action on one
car (Tiago EV, 24 kWh Long Range, 2024) and watching the bus through a Hiworld CAN adapter
(H1H2TA010A-221229) on the stereo's harness. Other years, variants and markets may differ.

Notation: the message number in hex, the byte (0 first) and the bit (7 the highest). "Confirmed" means the action
was repeated, or the value agreed with the instrument cluster. "Candidate" means it was seen once or inferred from
recordings, and the unit may be rough. "From recordings" means it was found by comparing the recorded drives with
signals already known (19 Dec 2026), fits all of them, and has not been tried on purpose.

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
| Front wiper by the stalk | 3B2 byte 6 bits 0-1, with 3B2 byte 1 bit 4 | byte 6: 2 low, 1 high, 0 not running by the stalk; byte 1 bit 4: 1 while low or high is set. Pushing the stalk down (a single wipe, or wiping while held) reads as low for as long as it is held. The AUTO position reads 0; a wipe the car makes by itself in AUTO showed once as a second of low, once not at all | likely (one labelled run low-high-low-AUTO and six pushes, each matched) |
| Cruise control | 247 | byte 3 bit 1: 1 while cruise is switched on (the cluster shows it); byte 0: 0x04 while + (up) is pressed, 0x08 while - (down) is pressed, about 0.1-0.2 s a press; byte 5: 00 off, 01 on and waiting, 06 for about half a second after a press it refused ("cruise not possible", standing). Engaged, and the stop/cancel button, not seen yet: the stop button showed nothing with cruise on but not engaged. The message is rare on the line (it comes at its changes) | likely (labelled: on, up twice, down three times, off) |
| Doors | 3B2 bytes 0-1 | byte 0: 0x10 front left, 0x80 front right; byte 1: 0x08 rear left, 0x01 rear right, 0x80 boot; 1 = open | confirmed |
| Gear selector | 286 byte 4 | 8 R, 1 N, 2 D, 7 S | confirmed |
| Gear really engaged | 269 byte 4 | 00 none (N), 04 D, 0C R; agreed with the selector but for 13 s of two hours, at the changes; S not seen | from recordings |
| Indicators, second copies | 2D0 byte 2 bit 7 (left), 2D0 byte 3 bit 4 (right) | 1 on, with each flash | from recordings |
| Steering angle without sign | 115 bytes 0-1 (the same in 28B bytes 0-1) | 45.55 steps a degree of the wheel | from recordings |
| Steering speed without sign | 0C0 byte 2 | about 3.9 degrees a second a step | from recordings |
| Reverse really engaged | 2D0 byte 1 bit 6 | 1 engaged | confirmed |
| Drive engaged | 244 byte 0 bit 6 | 1 in D or R (also while taking power back), 0 in N; also 1 with the key at ACC and the gun out, 0 with the gun in | from recordings |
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
| Speed, whole km/h | 4FC byte 4 | as a cluster would show it (0.97 of the wheels' speed) | from recordings |
| Metres driven, second counter | 3B4 bytes 2-3 | 16 bits, 1 m a step, no reset over a day | from recordings |
| Minute counter | 4FA bytes 1-2 | one a minute while the car is awake; asleep not known | from recordings |
| Course by GPS | 3C0 byte 0 | 2 degrees a step, 0 while standing | from recordings |

## Drive and battery

| Signal | Where | Values | Status |
|---|---|---|---|
| Charge | 245 byte 5 | not in proportion to the cluster's percent; see below. 0xFF = not valid (seen 3 s after the charging gun was pulled, key at ACC) | confirmed |
| Charging time left | 245 bytes 1-2 | hours = byte 1 >> 3, minutes = byte 2 / 4 (quarter hours); 4:00 down to 2:45 over an hour of AC charging, as the cluster showed | confirmed |
| Charging | 245 byte 3 | 02 while AC charging (from 15 s after the gun went in); 00 once the charge was stopped at the charger (80 while driving); bytes 1-2 then read 04 02 | from recordings |
| Charging gun in | 244 byte 1, upper half = 5 (bytes 0-1 read 20 50) | on from the gun going in to its coming out, also with the charge stopped at the charger and after the lock was released; seen pulled and put back | confirmed |
| Taking power back (regeneration) | 244 byte 1, upper half = 4 (bytes 0-1 read 40 40) | at every lift of the pedal on a drive; 3 (40 30 / 00 30) while ready otherwise, 0 with the car not ready | from recordings |
| Ignition on, not started | 244 byte 1, upper half = 1 (bytes 0-1 read 60 10) | 0 (60 00 / 40 00) with the ignition off or the key at ACC | from recordings |
| Starting | 244 byte 1, upper half = 2 (60 20) | for half a second as the key is turned to start, between 1 and 3 | from recordings |
| Range left | 2B7 | (byte 4 << 2 \| byte 5 >> 6) km, as the cluster shows | confirmed |
| Pack voltage | 243 | ((byte 4 & 0x3F) << 8 \| byte 5) x 0.05 V | confirmed |
| Power drawn by the drive | 248 | (byte 0 << 4 \| byte 1 >> 4), about 33 W a step (the A/C is not in it) | candidate |
| 12 V-side load | 248 | (byte 2 << 4 \| byte 3 >> 4): 0 at rest with the car not ready; rises while the front wiper runs (up to about 25-60 at a sweep), the front washer pumps (to about 24), and a little (to about 8) with the rear wiper and washer | candidate |
| Power taken back (regen) | 243 | (byte 3 << 2 \| byte 4 >> 6), about 115 W a step | candidate |
| Motor torque | 113 bytes 2-3 | big-endian minus 32768; + driving, - taking back | candidate |
| Energy use, trip A / B | 246 byte 3 / byte 7 | Wh/km, as the cluster | confirmed |
| Battery coolant temperature | 243 byte 1 | minus 40, °C: 52 -> 40 in two minutes once the A/C compressor ran for the battery at the start of a charge (too quick for the cells); 0x64 while the pump is stopped between the charge being cut and the gun's lock released | candidate |
| 12 V battery | 2D0 byte 0 | / 10 = volts | candidate |
| 12 V battery, other modules' readings | 4FA byte 6, 48C byte 4, 2B5 byte 1, 451 byte 0, 477 byte 7, 486 byte 2, 492 byte 2, 2D4 byte 7; 2C0 byte 1 and 2C4 byte 3 read 0.45 V lower | / 10 = volts | from recordings |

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
| A/C compressor running | 244 byte 2 bit 7 | 1 running: also with the cabin climate off while it cools the battery on a charge (on 15:54:59, off 16:05:27 on 20 Dec 2026, as the owner heard it stop); 248 byte 7 went 00 -> 02 and back with it | candidate |
| A/C compressor power? | 248 | (byte 4 << 4 \| byte 5 >> 4), roughly 5 W a step; but on a charge it rose to 180 as the compressor started and stayed 180 after it stopped: perhaps the power allowed, not drawn | in doubt |
| Cabin temperature | 2CB byte 0 | / 2 - 40 °C | candidate |
| Evaporator temperature | 2CB byte 4 | / 2 - 40 °C (about 8.5 °C with the compressor running) | candidate |
| Outside temperature | 4FC byte 5 | minus 40, °C | confirmed |
| Outside temperature, half degrees | 2B5 byte 0 (the same in 2BF byte 0) | / 2 - 40 °C | from recordings |
| Outside temperature, the raw sensor | 3B4 | x = (byte 5 << 5 \| byte 6 >> 3); °C = 63.05 - 0.0515 x (seen between 29 and 38 °C only) | from recordings |
| Cabin temperature, second copy | 4FA byte 7 | / 2 - 40 °C | from recordings |
| Climate on | 2D4 byte 3 | 08 on, 04 off | from recordings |
| Air-direction flap | 531 byte 3 (asked for), byte 4 (where it is) | asked for: 0 face, 50 face and feet, 100 feet, 150 feet and screen, 200 screen | from recordings (one file with presses) |
| Climate unit's cooling demand | 531 byte 0 | higher = less cooling wanted; 14.07 x set temperature - 4.86 x cabin - 1.12 x (2E2 byte 4 / 2 - 40) + 36.5 | from recordings |
| A temperature on the A/C's side | 2D4 byte 6 | not identified: 66-68 standing with the A/C off, down to 53 within three minutes of the A/C starting. It was listed here as "motor or coolant temperature" until 19 Dec 2026; it follows the A/C, not the drive | from recordings |
| Car's clock | 3C0 | hours, minutes, seconds, day, month | confirmed |

The climate panel's own state (temperature setting, fan step, air direction, AC, auto, recirculation, demisters) is
reported by the Hiworld adapter itself in its own message type 31; see `Car.kt` in CAN Link.

## The climate panel's request (1F1)

At every press of a climate button the car's bus carries 1F1 with the setting asked for (bytes 4-7 zero), about
50 ms after the climate status 23B has shown the same setting; bytes 0-3 of the two match (1F1 leaves out 23B's
byte 3 bit 7), 32 times of 36 in the recordings of 17-20 Dec 2026 (the other four in quick runs of presses). The
adapter's own program sends 1F1 for the stereo's climate keys, so 1F1 is how a setting is asked for.

| Byte | Bits | Meaning |
|---|---|---|
| 0 | high nibble | air direction, 1-5 (the adapter's climate message: 06, 05, 03, 0C, 0B) |
| 0 | low nibble | fan step, 0-7 |
| 1 | bit 7 | AUTO |
| 1 | bit 6 | fresh air (0 = recirculation) |
| 2 | bits 0-5 | temperature (the adapter's climate message byte 6 = this + 0x1F, in half degrees: 0x0B is 21.0 °C) |
| 2 | bit 6 | front demister |
| 3 | bit 6 | climate on |
| 3 | bit 5 | A/C (always set in the recordings: A/C off by itself was not seen) |

In 23B, byte 3 bit 7 is clear for a moment after a press and byte 4 then holds a code for the button (07, 09, 0B,
0D, 0F, 19, 1B seen; 01 otherwise). The adapter's own 1F1 is not safe to use: it fills in only the pressed key's
field and leaves the rest zero. A 1F1 sent by the adapter (version 3 of its added program, a correct copy of the
setting with the fan one step up, 20 Dec 2026) changed nothing: 1F1 is most likely not the request but a unit's
answer to the panel's own message 23B, which changes about 50 ms before it.

## Not found

No tyre pressures (the car has no TPMS). Power windows, horn and the cabin lamp were not found in the recordings
so far. Of the wipers only the front wiper's stalk is on this bus (above): the AUTO position, the front washer, the
rear wiper and the rear washer showed no bit of their own in labelled tries (20 Dec 2026), only as the 12 V-side
load.
