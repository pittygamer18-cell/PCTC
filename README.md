<p align="center"><img src="art/pctc-icon.png" width="160" alt="PCTC icon"></p>

# PCTC — Phone Convert To Console

Turn any Android phone into a game console. PCTC replaces your home screen with a neon console menu: pick a player,
then play phone games, emulator games and PC-streamed games from one place, with a controller or touch.

**Download:** get the latest APK from [Releases](../../releases/latest).

## Features
- Player select with 32 neon profile pictures, kid and guest players, and optional PINs
- A retro-meets-modern Home: a CRT "now playing" screen and a cartridge row of your recent games
- All your games in one menu: phone games, Nintendo DS, Nintendo 64, Game Boy / Advance, PSP and PlayStation
  (through emulators you install), plus PC games through Moonlight or Steam Link
- Theme Studio: 11 themes, plus your own HUD colors, glow, fonts, backgrounds and text size
- Notifications tab: every app's notifications in one place, opened and cleared with your controller
- Console-style settings for controllers, gameplay, emulators, audio, servers and players
- Servers tab: watch your PCs, Minecraft Java and Bedrock servers, Jellyfin or Plex and game servers, with status,
  response-time graphs, PC specs, temperatures and drive space, tips to keep each one running, offline warnings
  and Wake-on-LAN
- Works offline; Wi-Fi only adds box art, PC streaming and server checks
- Never deletes your apps or files: everything stays reachable from the Apps tab and Settings › Phone

## Install
1. On your phone, open the latest release and download the APK.
2. Open it. If Android asks, allow your browser or file manager to install unknown apps.
3. Open PCTC, press Home and pick **PCTC → Always** to use it as your home screen.
   Switch back any time: Android Settings › Apps › Default apps › Home app.

Needs Android 7.0 or newer. PCTC doesn't include any games: it links you to the emulators on the Play Store,
and you use game files you own.

## First run
1. Create your player: a name and a profile picture.
2. Settings › Emulators: link each console's games folder (PCTC only reads it).
3. Optional console lockdown: Settings › Gameplay › Console lockdown helper opens Android's Accessibility settings;
   turn on **PCTC Helper** there. It hides the pull-down panel, adds a floating PCTC button in games and lets you
   take screenshots by holding SELECT.
4. Optional notifications tab: open Notifications in PCTC and press A to turn on **Notification access** for PCTC.

If Android says **"Restricted setting"** when you turn on PCTC Helper or Notification access (Android 13 and newer do
this for apps installed from a file), open Android Settings › Apps › PCTC, tap the **⋮** menu › **Allow restricted
settings**, then try again.

## Servers tab
Add any server with **Servers › + Add server**: a Minecraft Java or Bedrock server, a website or media server
(Jellyfin, Plex…) or any game server by address and port. To see a PC's specs, temperatures, drives and services,
and to keep it awake, run the free [PCTC Server](pctc-server/) companion on that PC and pair it with the 6-digit code
it shows. PCTC checks servers from your phone only; nothing is sent anywhere else.

## Build it yourself
1. In Android Studio: **File → Open →** pick this folder and let Gradle sync finish.
2. **Build → Generate App Bundles or APKs → Generate APKs**, or plug in a phone and press ▶ Run.

- Look, themes and text: `app/src/main/assets/index.html`
- Consoles, emulators and file types: `app/src/main/assets/systems.json`
- App name: `app/src/main/res/values/strings.xml`

The fonts are under the SIL Open Font License (`app/src/main/assets/fonts/OFL-LICENSE.txt`).
