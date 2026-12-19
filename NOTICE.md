# Credits and third-party material

## 3D car model

The car pictures in both apps (`app/canlink/src/main/assets/car/`, the car layers and 3D tables in
`app/app/src/main/assets/pack/`, and `calib/car_top*.png`) are drawn from the 3D model
**"Tata Tiago" by BHP3D**, https://sketchfab.com/3d-models/tata-tiago-7ae10b287a184453b19a83ed5b37c007,
licensed under **Creative Commons Attribution 4.0** (https://creativecommons.org/licenses/by/4.0/).

Changes: recoloured; doors, boot and mirrors posed; rendered from above; thinned and converted into the apps' own
tables (`car_v.f32`, `car_i.u32`, `car_tex_*.png` hold the model's shape and its pictures in that converted form).
Two of the model's pictures, photographs of the infotainment screen and the instrument cluster, are replaced by a
plain colour. The original model file is not included in this repository.

These car files stay under Creative Commons Attribution 4.0. The PolyForm Noncommercial licence in `LICENSE` covers
the rest of the repository, not them.

## Names, and other makers' products

"Tata" and "Tiago" are names of Tata Motors; "Android" and "Android Auto" are Google's; Flyaudio, Autochips,
MediaTek, Hiworld, Baony and Harman are the names of their owners. They are used here only to say what this works
with. This project is not made, endorsed or supported by any of them.

No code, program or file of theirs is included. Where the apps talk to the stereo's own software, the CAN adapter
or the 360 kit (which service to ask, which message means what, which setting is read), that was found by trying
it on one unit and by looking at how that software behaves, for the sole purpose of making these apps work with
it, and is written down in the comments as what was observed. It may be wrong on another unit or version.

## Build tools

The Gradle wrapper (`app/gradlew`, `app/gradle/wrapper/`) is part of Gradle, licensed under the Apache License 2.0.
The apps are built with Kotlin and Android libraries under their own licences (Apache License 2.0).
