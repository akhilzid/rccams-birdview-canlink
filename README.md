# RC Cams 360° bird view and CAN Link

Two Android apps for a car fitted with an aftermarket Android stereo (Flyaudio/Autochips platform, Android 9,
1280×720) that has a four-camera 360° kit and a Hiworld CAN adapter.

**Supported cars:** Tata Tiago EV (2024). It is the only car so far; see "Other cars" below.

- **Bird view** (`app/app`, package `com.rcc.birdview`): its own 360° view from the kit's four cameras, in place of
  the kit's stock app. A view from above with the car drawn in, a 3D view, a "ground memory" that paints the ground
  under the car from what the cameras saw a moment before, parking guides that follow the steering, rear parking
  sensor distances, folding-mirror handling, a small rear or side picture over other apps, and recording.
- **CAN Link** (`app/canlink`, package `com.rcc.canlink`): reads the car through the CAN adapter and can be the
  stereo's home screen: charge and range, power and regen, pedal and brake, the four wheels' speeds, doors, the car's
  lamps and indicators on its picture, climate, trip, now playing, Android Auto inside the home screen, a notice for phone calls, and pop-ups for doors and climate
  over other apps.
- **Parking sensors without the stock head unit:** on the car this was built on, the rear parking sensors work
  completely, distances on the screen and the beep, with the car's stock head unit removed.

**This is not a safety device.** Look around you, use the mirrors, and do not rely on either app while driving.

**This is one car's working set-up, published as it is.** It was built on a single car and stereo and is not a
product. Both apps run as part of Android's system on the stereo and change how the stereo behaves; read "What the
apps change on the stereo" before installing anything. There is no warranty of any kind (see `LICENSE`).

## Screenshots

**CAN Link** as the stereo's home: the dashboard, and Android Auto shown inside the home beside the car's readings
(the car's doors were open when these were taken).

| Dashboard | Android Auto in the home |
|---|---|
| ![Dashboard](docs/screenshots/dashboard.png) | ![Android Auto in the home](docs/screenshots/android_auto.png) |

Charging: the charging gun at its socket on the car's picture (green while the battery takes charge), the time left
and when the charge should end, by the stereo's clock. The car's lamps were on, so the screen has its darker night
look, and the front doors were open.

![Charging](docs/screenshots/charging.png)

A phone call while another app is in front: a notice with the caller and buttons, then a slim bar for as long as the
call lasts (the caller here is made up).

| Incoming call | Call in progress |
|---|---|
| ![Call notice](docs/screenshots/call_notice.png) | ![Call bar](docs/screenshots/call_bar.png) |

**Bird view.** These pictures are **simulated**: the real app, running on a virtual device, is given made-up camera
pictures of a car driving over a chessboard (worked out from the cameras' calibration by `sim/synth_board.py`) and the
wheel and steering values that go with them (`sim/synth_play.py`). Everything on the screen is drawn by the app. The
board is flat and nothing stands on it, so they do not show how things that stand up (walls, other cars) are
stretched in any view from above; the animations run faster than real time.

| Reversing: the ground kept under the car, guides that follow the steering | 3D view |
|---|---|
| ![Bird view while reversing](docs/screenshots/birdview.jpg) | ![3D view](docs/screenshots/birdview_3d.jpg) |

The whole drive (straight, a bend, a stop, then reversing), and the same drive in the 3D view:

| ![The drive from above](docs/screenshots/birdview_drive.gif) | ![The drive in 3D](docs/screenshots/birdview_3d.gif) |
|---|---|

Folding mirrors: the mirror cameras then look elsewhere, and the app, which tells the fold from the picture, switches
to its tables for folded mirrors a few seconds later (until then the sides are askew), and back when they unfold.

| Mirrors folded | Folding and unfolding |
|---|---|
| ![Mirrors folded](docs/screenshots/birdview_folded.jpg) | ![Mirrors folding](docs/screenshots/birdview_fold.gif) |

## What it needs

- The stereo must be signed with Android's public platform **test** key, as many such units are: both apps are
  system apps signed with that key. They will not install as system apps on a unit signed with a private key.
- The cameras come from the 360 kit as one camera id that gives all four pictures as a 2×2 tile (3840×2160 on
  this unit). The camera numbers, picture layout and stock app's package are set in the bird view's code.
- The **calibration in `calib/` is for one car's cameras.** Another car's cameras sit and point differently, so
  its own calibration is needed. `sim/calibrate.py` is the fitter, but the tool that makes its input from
  recordings is not included, so a new calibration cannot be made from this repository alone.
- CAN Link reads the adapter's own messages (doors, indicators, climate, parking sensors, steering) as the adapter
  is sold. The car's raw bus values (wheel speeds, charge, power, pedal, brake and the rest in `docs/bus-map.md`)
  need an adapter that passes raw CAN frames on, which the stock adapter does not; how that was done is not part of
  this repository. Without it those readings stay empty.

## What the apps change on the stereo

Nothing below happens until its switch is turned on in the app, unless it says "always".

**CAN Link**

- *Read the adapter directly* (off as shipped; without it the app reads nothing): CAN Link opens the adapter's
  serial line itself. Two readers on one line would split the data, so it switches the stereo's own reader off (the
  service `DataService` of `com.flyaudio.carservice`) and stops that package. The stereo's own car screens then
  have no data. While reading, CAN Link also **writes** to the adapter: the clock once a minute, and, with *Read
  the car's raw bus* on, a command every two seconds asking for raw messages for as long as none come. That command
  is only understood by an adapter with the added program; what an adapter as sold makes of it is not known, which
  is why that switch is off as shipped in this build.
- *Home screen* (off as shipped): CAN Link becomes the stereo's home. The stereo's launcher and its widgets
  (`com.flyaudio.launcher`, `com.flyaudio.launcher.widget`) are switched off, and the default home is changed.
  The home lists the installed apps, shows what other apps are playing (with play, pause and skip), and hides the
  stereo's bottom bar while it shows (a swipe up from the bottom edge brings the bar back for a moment).
- *Android Auto in the home* (on as shipped, while the home is on): the home connects to the stock Android Auto
  app's service and shows its picture inside the home, down to the screen's edge. For that it writes the system
  setting `persist.androidauto.pixelAspectRatio`, which the stereo's Android Auto service passes to the phone at
  each connection, so that the phone draws a picture of the home's shape. The stock Android Auto app's own full
  screen is not made for that shape and may show it stretched. With this switch or the home switched off, the plain
  value is written back; the phone takes it at its next connection.
- *Calls leave the screen alone* (on as shipped): at a phone call the stock Android Auto app opens its own full
  screen over whatever is showing, the cameras included. CAN Link stops that with an Android **activity
  controller**: Android then asks CAN Link before every screen starts, on the whole stereo, and CAN Link refuses
  that one screen unless it was opened by hand. Android holds only one such controller (`am monitor` replaces it).
  Instead, CAN Link shows a notice over other apps with the caller's number and, from the **contacts the phone
  has shared with the stereo**, the caller's name, and buttons to answer, decline or end the call through the
  stereo's telephone service. Numbers and names are shown only; they are not written to the log or stored.
- *Back after the car is switched on* (always): the app enters itself on the stereo's start-at-wake list (the
  quick-boot manager's list and the property `sys.qb.startapp_onresume`) and starts at boot.
- *Night look* (on by default): the home is drawn dimmer while the car's park lamps or headlamps are on, or after
  sunset. For the sunset it listens to positions other apps have asked the stereo's GPS for; the position is held
  to the whole degree in memory and is not written to the log or stored. Android Auto's own picture is not dimmed.
- *Android Auto's day and night by the car* (off by default, a trial): the stereo's Android Auto receiver announces
  a night signal to the phone and never sends it, so "Automatic" day/night on the phone stays on day. With this on,
  a small part of CAN Link runs **inside the receiver's process** (both belong to the system user) and calls the
  receiver's own, unused night report while a phone is connected. The stereo's program is not changed, and it is
  only done on the receiver build it was written for. Updating or stopping CAN Link then also restarts the receiver.
- *What it keeps* (always): a log, the tyre record `tyres.csv` (odometer, time and the wheels' pulse counts for each
  kilometre) and, with *Record the line*, everything the adapter sends, in the app's folder on the stereo's shared
  storage (`Android/data/com.rcc.canlink/files`). On Android 9 other apps with the storage permission can read that
  folder.

**Bird view**

- When it shows, it takes the cameras from the kit's stock 360 app (`com.baony.avm360`), which is switched off
  meanwhile and switched on again afterwards. With *Always on*, the stock app stays off and the bird view holds the
  cameras whenever the ignition is on.
- It opens by itself in reverse (a switch), starts at boot and when the stereo wakes, and turns the cameras off
  when the stereo's processor gets too hot (85 °C).
- **Recording:** with *Always on* and recording on, all four cameras are recorded whenever the ignition is on, as
  one-minute files on the external disk, each with the speed, the steering and every message from the adapter
  beside it. When the disk fills, the oldest files are **deleted automatically**, the stock app's own recordings
  in `DCIM/Camera` among them. Files marked with a star are kept.
- It uses the stereo's GPS for the car's speed and for day or night. The position is not stored.
- It writes the car's clock through the adapter (the stock app sends a wrong afternoon hour on a 12-hour clock).
- The remembered ground under the car is moved by the car's own wheels when CAN Link tells them. The wheels do not say
  which way they turn, and nothing on this car's bus does: the gear is taken at its word until the car's turning
  sensor, against the steering wheel, or the pictures show otherwise (rolling down a slope against the gear). A roll
  shown to go the other way is turned round from its start; until a roll's direction has been shown, nothing of it
  is added to the remembered ground.
- Folding mirrors are told from the picture. On the car it was built on, the mirrors' fold motors are also wired
  to two of the stereo's inputs; that wiring is particular to that car. It tells CAN Link whether the mirrors are
  folded; CAN Link draws them folded on its car picture and warns when the car is driven above 15 km/h with them
  in. With the wires, the ground the two mirror cameras show is drawn without colour for the two seconds the mirrors
  swing, from a look taken just before: moved with the car when CAN Link tells the wheels' turns, standing still
  otherwise (as the 3D view or a side view does); front and rear views stay live. The strip of ground beside the car
  that the folded cameras no longer see is filled from that same look, where the ground memory does not hold it
  already.
- Its tables (about 56 MB, made for one car's cameras) are kept apart from the program as a **data set**: a
  package built with them copies them into the app's storage once; a package built without them (`-PleanPack`,
  3 MB) uses the set that is there. A new set can be placed with `tools/pack_push.py` and is checked file by file
  before it is used. See [docs/data-set.md](docs/data-set.md).
- Its log and recordings are on shared storage too. The log is kept to about 2 MB, with the one before it beside it.

**Before removing either app, turn its switches off** (*Home screen*, *Read the adapter directly*, the bird view's
*Always on*), or the stereo's own parts stay switched off. If an app was removed with them on:

    adb shell pm enable com.flyaudio.launcher
    adb shell pm enable com.flyaudio.launcher.widget
    adb shell pm enable com.flyaudio.carservice/com.flyaudio.carservice.DataService
    adb shell pm enable com.baony.avm360

## Other cars

Everything here was made on one Tata Tiago EV, and these parts are that car's own. Another car needs its own:

- **the cameras' calibration** (`calib/`, and the tables made from it in `app/app/src/main/assets/pack/`): where
  each camera sits and points;
- **the car's messages** (`docs/bus-map.md`, read in `Car.kt` of CAN Link): which CAN message carries what, and the
  figures that go with them (the charge curve, the wheels' pulses a turn, the tyre's size);
- **the car's pictures and 3D tables** (`app/canlink/src/main/assets/car/`, the `car_*` files of the pack): drawn
  from a 3D model of the car;
- **the car's measures** (`sim/car.py`): length, width, wheelbase, track, where the wheels and mirrors are.

The stereo is a separate matter: the apps also rely on this stereo's own software (its car service, its Android
Auto app, its quick-boot manager) and on this 360 kit and CAN adapter, as described above. Another car with the
same stereo, kit and adapter needs only the parts in the list.

There is no switch between cars yet. If a second car is added, these parts will be given a place of their own for
each car.

## How far it can be trusted

- Both apps hold system rights. Their services, their testing interfaces and the messages between them are closed
  to ordinary apps (they need a permission only the system and adb's shell hold). Some messages that come from the
  stereo's own software are taken as they come, because their senders could not be checked: another app on the
  stereo could pretend "reverse engaged" or "ignition off" to the bird view. An app signed with the same public
  test key could do anything these apps can, as on any unit signed with that key.
- The apps contain screens and switches left from trying things out (under *Diagnostics* in CAN Link).
- The details of the stereo's own software that the apps rely on were worked out on one unit and one software
  version. On another version they may be wrong.

## Building

The apps are plain Gradle projects (Android Gradle Plugin, Kotlin), built from `app/` with the Android SDK
(`ANDROID_HOME` set, or `sdk.dir` in `app/local.properties`):

    cd app
    ./gradlew :app:assembleDebug :canlink:assembleDebug

Both are signed with the platform test key from `app/keys/platform.p12` (not included). Make it from AOSP's
public test key (`build/target/product/security/platform.pk8` and `platform.x509.pem` in the Android source):

    openssl pkcs8 -inform DER -nocrypt -in platform.pk8 -out platform.key
    openssl pkcs12 -export -in platform.x509.pem -inkey platform.key -name platform \
        -out app/keys/platform.p12 -passout pass:android

The `sim` build type (`assembleSim`) makes ordinary apps under other names, for trying the screens on a virtual
device. No recordings are included; the screens then show empty readings.

Install on the stereo (adb over Wi-Fi), for example:

    adb push app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/bv.apk
    adb shell pm install -r -g /data/local/tmp/bv.apk

## The bird view's tables

The bird view draws from tables made ahead on a computer, in `app/app/src/main/assets/pack/`. They are rebuilt
from the calibration with the Python tools in `sim/` (Python 3 with numpy, scipy, opencv-python-headless and
moderngl):

    python sim/export_app.py calib/pm_v4.json app/app/src/main/assets/pack
    python sim/export_app.py --fold calib/pm_v4_folded.json app/app/src/main/assets/pack calib/fold_pairs.json
    TIAGO_MODEL=/path/to/tata_tiago.glb python sim/export_app.py --car app/app/src/main/assets/pack

The last step draws the car from the 3D model (see NOTICE.md for where to get it). The movement-measuring tables
(`sheet_map.f32`, `sheet_w.rgba`) in the repository were made by an earlier version of these tools; a rebuild gives
slightly different ones. `sim/` holds the tools the export needs; some of its files name inputs or other tools that
are not in this repository and will not run without them.

## The car's bus

`docs/bus-map.md` lists the CAN messages decoded on this car: what each value is, where it sits, and how sure it is.

## Licence

PolyForm Noncommercial 1.0.0 (`LICENSE`): free to use, change and share for any noncommercial purpose, as long as
the licence and its Required Notice go with every copy. Commercial use needs a separate licence from the licensor.
The car pictures and the car's 3D tables are not under that licence: they come from a model under Creative Commons
Attribution 4.0 and stay under it. Third-party material and credits: `NOTICE.md`.
