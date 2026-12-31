# FreeDroid VM

Run **Arch Linux**, **Debian**, **Ubuntu** and **Gentoo** on Android — as a fast container **or** as a real QEMU hardware virtual machine. Native Android app, **no root required**, with a **built-in virtual keyboard** and **touch screen** controls.

[![Download APK](https://img.shields.io/badge/Download-FreeDroidVM.apk-7C3AED?style=for-the-badge&logo=android)](https://github.com/xdguyissocoo/FreeDroidVM/releases/latest/download/FreeDroidVM.apk)

Direct download: https://github.com/xdguyissocoo/FreeDroidVM/releases/latest/download/FreeDroidVM.apk

## Two engines, four distros

| Distro | Fast container (PRoot) | Real hardware VM (QEMU) |
|---|---|---|
| **Arch Linux ARM** | Official ArchLinuxARM aarch64 rootfs | Arch Linux ARM64 cloud qcow2 |
| **Debian 12 Bookworm** | Debian bookworm aarch64 rootfs | Official Debian nocloud arm64 qcow2 |
| **Ubuntu 24.04 Noble** | Ubuntu noble aarch64 rootfs | Official Ubuntu cloud arm64 image |
| **Gentoo** | Latest arm64 openrc stage3 | Official Gentoo arm64 console qcow2 |

### Fast Container mode (PRoot)
Real Linux userland with `pacman` / `apt` / `emerge`, internet access, terminal (xterm.js) and an optional XFCE graphical desktop streamed over VNC/noVNC. Runs at native ARM64 speed without root or a separate kernel.

### Real Hardware VM mode (QEMU)
Boots a **genuine ARM64 virtual machine**: UEFI firmware (`edk2-aarch64-code.fd`), virtio GPU/net/disk, USB keyboard/tablet, its own Linux kernel and bootable disk image, displayed in-app via VNC/noVNC. QEMU 11.1.4, its libraries, firmware and romfiles are bundled inside the APK.

> **Important:** Android normally does not expose `/dev/kvm` to apps, so QEMU uses TCG software emulation. It is a real VM (separate kernel, UEFI, virtual hardware) but booting takes ~1–3 minutes and performance is slow. Containers are much faster for everyday use. A device with `/dev/kvm` exposed (rare, rooted) could be accelerated in a future version.

## Built-in virtual keyboard & touch screen

- **No system keyboard needed.** A full on-screen QWERTY keyboard with `Ctrl`, `Alt`, `Shift`, `Esc`, `Tab`, `F1–F12`, arrow keys, `Home`/`End`/`PgUp`/`PgDn`, `Del`, `Backspace`, `Enter` works in both the terminal and the graphical VNC display.
- **Touch screen:** tap to click on the VNC desktop; the **Tap: Left / Right / Middle** button switches touch click button (right-click support for desktop menus); two-finger gestures pass through to noVNC.
- **Ctrl+Alt+Del** button, **Console** button (VM serial boot log / container desktop setup log), **Stop** button, adjustable VM RAM (512 MB – 4 GB) and CPU count (1–4).

## VM logins

- **Debian** VM: `root` (no password)
- **Gentoo** VM: `root` (no password)
- **Ubuntu** VM: `ubuntu` / `freedroid` (set automatically via cloud-init)
- **Arch** VM: `arch` / `freedroid` (set automatically via cloud-init)
- Container mode logs in as `root` automatically.

## Install & use

1. Download `FreeDroidVM.apk` from [Releases](../../releases/latest), open it and allow installation from unknown sources.
2. Tap **+ Install / Download**:
   - **Fast Container (PRoot)** → pick a distro → Install.
   - **Real Hardware VM (QEMU)** → pick a distro → Download VM image.
   - Or **Import image** to load your own `.tar*`/`.iso` rootfs or `.qcow2`/`.img`/`.raw`/`.iso` disk image. Compression is detected from magic bytes (`.xz`, `.gz`, `.bz2`, `.zst`, `.zip`, `.lzma`, `.zlib`, `.tar.*` and uncompressed), so filenames and URL query strings do not matter.
3. Downloads run in a foreground service with a notification (disable battery optimization for uninterrupted large downloads).
4. On a distro card:
   - **Shell** → container terminal with virtual keyboard.
   - **Desktop** → installs XFCE + TigerVNC on first launch and opens the desktop with virtual keyboard and touch controls.
   - **Boot VM** → starts the QEMU VM and shows its screen via noVNC.
   - **✕** → remove container and/or VM disk image.

> Disk space: container rootfs ~380–800 MB; QEMU images ~300 MB (Arch), ~392 MB (Debian), ~604 MB (Ubuntu), ~1.2 GB (Gentoo). The APK includes the QEMU runtime (~25 MB compressed).

## Build from source

Requires `aapt2`, `javac`, `d8`, `apksigner`, `keytool`, `zip`, and an Android C cross-compiler (`aarch64-linux-android-clang`, `x86_64-linux-android-clang`, `armv7a-linux-androideabi-clang`, `i686-linux-android-clang` — Termux / AntiGem on Android, or Android NDK on Linux):

```sh
./build.sh
```

Produces `./FreeDroidVM.apk` signed with `keystore/debug.keystore`. `build.sh` builds `libfdvmpty.so` for every ABI whose cross-compiler is installed; set `CC_<ABI>` to override compiler names (e.g. `CC_x86_64=...`).

## Universal decompression / architecture support

VM image decompression and rootfs tar extraction are **100% pure Java** (`UniversalDecompress.java`, using XZ for Java, Apache Commons Compress, Commons IO and `unzstd`) — no `busybox`/`unxz`/native decoder binaries and no `sun.misc.Unsafe`. This works identically on **arm64-v8a, x86_64, armeabi-v7a, x86 and any other ABI**, and handles xz, gzip, bzip2, zstd, zip, lzma, zlib, tar and uncompressed images detected by magic bytes.

The bundled QEMU ARM64 binary and PRoot helpers are compiled for `arm64-v8a`; booting a QEMU VM or running a PRoot shell needs an arm64-v8a device, while downloading/decompressing/importing images works everywhere. On non-arm64 devices the app automatically uses the pure-Java rootfs tar extractor (symlinks, hardlinks and permissions included).

## How it works

- **PRoot** userlands are extracted from official distro rootfs tarballs (native tar/busybox on arm64, pure-Java tar extractor on all other ABIs) and executed with `proot -0 -r <rootfs>` using bundled `proot`, `loader`, `busybox`, `tar`, `unzstd`, `unsquashfs` and Android's `/system/bin/linker64` (noexec-safe).
- **QEMU** is extracted on first VM launch from `assets/qemu` into `codeCacheDir` (executable, app-private) and launched with `-M virt -cpu max -bios edk2-aarch64-code.fd -display none -vnc 127.0.0.1:0`.
- The app runs a local HTTP/WebSocket server (`LocalHttpWsServer` + `WsTcpProxy`) serving noVNC and bridging WebSockets to the local VNC port, so the VM screen renders inside a `WebView` with touch and virtual keyboard input.
- Cloud-init `NoCloud` seed is supplied as a QEMU `vvfat` drive labelled `CIDATA` for Ubuntu and Arch images; Debian/Gentoo console images boot directly to a passwordless root prompt.

## License

MIT — see [LICENSE](LICENSE).
