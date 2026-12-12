# Third-party notices

PCTC's built-in emulator is made from these open-source projects. Their source code is available at the links
below; PCTC ships them unmodified.

| Component | What it does in PCTC | License | Source |
|---|---|---|---|
| LibretroDroid 0.14.0 | Runs libretro cores on Android (video, audio, input, saves) | GPL-3.0-or-later | https://github.com/Swordfish90/LibretroDroid |
| melonDS (libretro core) | Nintendo DS | GPL-3.0 | https://github.com/libretro/melonDS |
| Mupen64Plus-Next (libretro core) | Nintendo 64 | GPL-2.0 | https://github.com/libretro/mupen64plus-libretro-nx |
| mGBA (libretro core) | Game Boy, Game Boy Color, Game Boy Advance | MPL-2.0 | https://github.com/libretro/mgba |
| PPSSPP (libretro core and assets) | PSP | GPL-2.0-or-later | https://github.com/hrydgard/ppsspp |
| PCSX ReARMed (libretro core) | PlayStation | GPL-2.0 | https://github.com/libretro/pcsx_rearmed |

The prebuilt cores (`app/src/main/jniLibs`) and PPSSPP's assets (`app/src/main/assets/cores/ppsspp-assets.zip`,
with the web debugger and non-English languages removed) come from
[LemuroidCores](https://github.com/Swordfish90/LemuroidCores), tags 1.17.0 and 1.15.

The full text of each license is in each project's repository.
