package com.freedroid.vm;

import android.graphics.Color;

import java.util.ArrayList;
import java.util.List;

public class DistroCatalog {
    public static final String QEMU_ARCH_LATEST = "QEMU_ARCH_LATEST";
    public static final String QEMU_GENTOO_LATEST = "QEMU_GENTOO_LATEST";

    public static List<Distro> all() {
        List<Distro> list = new ArrayList<Distro>();
        list.add(new Distro(
            "arch",
            "Arch Linux ARM",
            "Rolling release, minimal base (pacman)",
            "🏹", Color.parseColor("#1793D1"),
            "http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz", 650,
            QEMU_ARCH_LATEST, "qcow2", "arch", "freedroid", true, 300
        ));
        list.add(new Distro(
            "debian",
            "Debian 12 Bookworm",
            "Stable, rock-solid (apt)",
            "🌀", Color.parseColor("#D70A53"),
            "https://github.com/termux/proot-distro/releases/download/v4.17.3/debian-bookworm-aarch64-pd-v4.17.3.tar.xz", 380,
            "https://cloud.debian.org/images/cloud/bookworm/latest/debian-12-nocloud-arm64.qcow2",
            "qcow2", "root", null, false, 392
        ));
        list.add(new Distro(
            "ubuntu",
            "Ubuntu 24.04 Noble",
            "Popular LTS with desktop/app support (apt)",
            "🟠", Color.parseColor("#E95420"),
            "https://github.com/termux/proot-distro/releases/download/v4.17.3/ubuntu-noble-aarch64-pd-v4.17.3.tar.xz", 450,
            "https://cloud-images.ubuntu.com/noble/current/noble-server-cloudimg-arm64.img",
            "raw", "ubuntu", "freedroid", true, 604
        ));
        list.add(new Distro(
            "gentoo",
            "Gentoo Linux",
            "Source-based rolling distro (emerge)",
            "🧬", Color.parseColor("#54487A"),
            "GENTOO_LATEST", 800,
            QEMU_GENTOO_LATEST, "qcow2", "root", null, false, 1180
        ));
        return list;
    }

    public static Distro byId(String id) {
        for (Distro d : all()) if (d.id.equals(id)) return d;
        return null;
    }
}
