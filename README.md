<img src=".github/banner.png" alt="D-Modem/app: A dial-up modem in your pocket" width="100%">

# D-Modem app

[![part of D-Modem suite](https://raw.githubusercontent.com/D-Modem/brand/main/badges/d-modem-suite.svg)](https://github.com/D-Modem)

Android/iOS app: V.92 over a SIP call.

The app is a V.92/V.90/V.91, V.34 and class 1 fax modem. Its telephone
line is the G.711 call of a SIP account, through Wi-Fi or mobile data. The
modem is the open modem core and DSP of
[D-Modem](https://github.com/D-Modem/D-Modem), built for the phone. You do
not need modem hardware. Toward a BBS on a real phone line, the app is the
digital modem, at up to 56000 bit/s downstream. Toward another digital
modem, it uses V.91 at up to 62667 bit/s in the two directions.

- A terminal, a dialling directory and the AT console of the modem
- Class 1 fax at up to 14400 bit/s: the app sends PDFs and images, and receives faxes as PDFs. T.38 is also available
- Voice calls through the modem on the speaker and microphone of the phone, and an answering machine that keeps messages on the phone (disabled until you enable it)
- The external modem of a vintage computer, on a USB serial adapter, [pico-serial](https://github.com/D-Modem/hardware), Bluetooth serial or TCP
- Real phone lines through USB modems (for example, the pico-serial Line stick), a Hayes modem on a serial adapter, a MultiTech MT9234MU USB modem, or a Bluetooth modem
- Two phones as the line for each other, through Wi-Fi or Bluetooth, without a SIP account
- The mobile calls of the phone as a slow line, where Android permits it

## Nightly builds

The [nightly release](https://github.com/D-Modem/app/releases/tag/nightly)
has the apps from the newest build of `main`. A workflow
(`.github/workflows/nightly.yml`) replaces the release one time each day.
When `main` has no new commits, the release does not change.

- `dmodem-android.apk`: the Android app (release build).
- `dmodem-android-debug.apk`: the Android app (debug build). It has a
  different key. Remove the release build before you install it.
- `dmodem-ios-unsigned.ipa`: the iOS app. It is not signed. Sign it
  again for your device (for example, with AltStore or Sideloadly).

These builds are not stable releases.

## Quick start

Android: open the project in Android Studio, or do these commands:

    git submodule update --init
    ./gradlew assembleDebug

iOS: refer to [docs/ios.md](docs/ios.md). The full procedures, with Docker,
are in [docs/building.md](docs/building.md).

## Documentation

The documentation is also a website, [d-modem.github.io/app](https://d-modem.github.io/app/). It has reference pages that are made from the code.

[docs/](docs/README.md) has these topics:

- The modem, fax, voice calls, adapters and phone lines
- Each screen of the app
- The build for Android and iOS
- The source layout

## The D-Modem suite

| Repository | What it is |
| --- | --- |
| [D-Modem](https://github.com/D-Modem/D-Modem) | The open V.92 softmodem: dmodemd, libdmodem and the Asterisk, FreeSWITCH and ARI modules |
| [app](https://github.com/D-Modem/app) | The D-Modem app for Android and iOS: a dial-up modem on a SIP call |
| [gui](https://github.com/D-Modem/gui) | The D-Modem desktop app for Windows, macOS, Linux and Haiku, with the modem built in |
| [hardware](https://github.com/D-Modem/hardware) | pico-serial: RP2040 serial adapters and phone-line USB sticks |
| [login](https://github.com/D-Modem/login) | dmodem-login: the login, menu and LDAP provider for dial-up callers |
| [bbs](https://github.com/D-Modem/bbs) | A bulletin board for telnet, SSH, TN3270, TN5250 and modem callers |
| [pbx](https://github.com/D-Modem/pbx) | D-PBX: a telephone system for modems, fax, dial-up providers and bulletin boards |
| [brand](https://github.com/D-Modem/brand) | Logos, colours, type, the naming guide and the shared website theme |

## Licence

GNU Affero General Public License version 3 only ([COPYING](COPYING)), or a
commercial licence from the D-Modem Authors ([COMMERCIAL-LICENSE.md](COMMERCIAL-LICENSE.md)), the same as
D-Modem. The build downloads libre (BSD-3-Clause) and Mbed TLS (Apache-2.0).
LICENSING.md of D-Modem gives the details. Contributions come with a contributor agreement ([CONTRIBUTING.md](CONTRIBUTING.md)).
