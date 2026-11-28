# EDL Flasher

Android app for Qualcomm Emergency Download (EDL) mode. It talks to the device over USB
(VID `05C6`, PID `9008` for EDL and `900E` for ramdump) and implements the Sahara and Firehose protocols.

## Features

- USB access through the Android USB Host API, or through **libusb** (wrapping the fd that Android grants).
- Sahara: handshake, device info (serial, HWID, chip ID v3, root key hashes) and programmer upload.
- Firehose: configure, storage info, read / write / erase per partition, LUN or raw sectors.
- GPT: scan every LUN, show partitions.
- Firmware flashing from a folder with `rawprogram*.xml` and `patch*.xml`, including Android sparse images.
- Dump a LUN as a `rawprogram.xml` plus images, UFS provisioning XML, raw Firehose XML.
- Sahara memory-debug ramdump with region filters.
- Power (reset / off / EDL), storage type and slot settings, live console, cancel.
- Material 3 UI with dynamic colour on Android 12+.

## Build

```
./gradlew assembleDebug                 # with libusb (fetched and built with CMake)
./gradlew assembleDebug -PwithLibusb=false   # Android USB API only
```

CI (`.github/workflows/build.yml`) builds the debug APK and uploads it as an artifact.

## Use

1. Connect the phone in EDL mode (9008) through an OTG adapter.
2. Accept the USB permission prompt.
3. Device tab: *Device info*, then *Programmer*, and pick the Firehose programmer (`prog_*.mbn`/`.elf`).
4. Partitions tab: scan, then read or write a partition.
5. Flash tab: choose the firmware folder and flash it.

**Warning.** Flashing and erasing can permanently brick a device. Use the correct firmware for your exact model and keep a backup.

## Credits

The protocol behaviour is ported from [strongtz/edl-ng](https://github.com/strongtz/edl-ng)
(QCEDL.NET / QCEDL.CLI), which is based on work by Rene Lergner (@Heathcliff74xda). Check edl-ng's
license before you redistribute this project.
