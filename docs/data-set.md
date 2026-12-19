# The bird view's data set

The bird view draws with tables that are made for one car: where each point of its pictures comes from in the four
cameras, the masks, and the car's 3D model. Together they are about 56 MB, against 3 MB of program. They are kept
apart from the program so that whatever makes them (today `sim/export_app.py`; later a calibrator or a generator of
its own) and however they reach the stereo, the program only has to read one thing: a **data set**.

## What a data set is

A folder of files with a list, `set.txt`:

```
format 1
generator export_app.py
car_model tata-tiago-ev-2024
calibration pm_v4.json
file <SHA-256, 64 hex digits> <bytes> <part> <name>
file ...
```

- `format`: what the program can read. This program reads format 1 and refuses any other.
- `generator`, `car_model`, `calibration`: for people and logs; the program does not act on them.
- `file` lines: every file of the set, `pack.json` among them, with its SHA-256 and length. Names are plain file
  names (no folders). `part` is `model` for files that are the same for every car of a model (the 3D car and its
  textures) and `calibration` for everything made from one car's cameras and its mask.

`sim/pack_seal.py <folder> [car model]` writes the list for a folder.

## Where the program takes its data from

1. A data set in the app's own storage, if there is one.
2. Else the data built into the package (`assets/pack`), if the package was built with it.
3. Else nothing: the log says so, and the views that need tables do not draw.

A package built with `-PleanPack` carries no data (3 MB in place of 59); without the flag it carries its data as
before, so a build from the source works without a second step.

A package that carries data makes it a data set in the app's storage at its first start (checked against the
built-in `set.txt`), once for each new built-in data. So a package with data always brings its data, and a package
without data installed after it finds that set there. A set placed by hand after that stays in use until a package
with other data is installed. The built-in data is then on the stereo twice (in the package and as a set) until a
package without data replaces the first.

## Placing a data set

`tools/pack_push.py <folder> <device>` sends it to the staging folder,
`Android/data/com.rcc.birdview/files/pack_in` on the shared storage, and writes a file `READY` last. Only files
that differ from the set in use are sent.

At its next start the app takes the staged set in:

- every file is copied into the app's own storage while its length and SHA-256 are checked against the list;
- a file the staging folder lacks is taken from the set in use, if that has the very same one;
- only a set that is whole replaces the one in use; the one before it is kept and is used again if the new one is
  ever found broken (at each start the list and the files' lengths are looked at; the SHA-256 is checked when a set
  is taken in);
- a set that is not as its list says, or of another format, is refused: the set in use stays, and the reason is left
  in the staging folder as `REFUSED.txt` and in the app's log.

The log says which data is used: `tables: data set <id>` or `tables: built in`. The list of the set in use is left
in `Android/data/com.rcc.birdview/files/pack_current.txt` for tools.

The staging folder is on shared storage, where other apps with the storage permission can write on Android 9; the
checks guard against a broken transfer, not against another app putting a set of its own there.
