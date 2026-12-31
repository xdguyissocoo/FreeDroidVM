package com.freedroid.vm;

public class Distro {
    public final String id;
    public final String name;
    public final String description;
    public final String emoji;
    public final int accent;
    public final String prootUrl;
    public final String qemuUrl; // direct URL, or special marker
    public final String qemuFormat; // qcow2 or raw
    public final String qemuUser;
    public final String qemuPassword; // null = passwordless root
    public final boolean qemuNeedsSeed;
    public final long prootSizeMb;
    public final long qemuSizeMb;

    public Distro(String id, String name, String description, String emoji, int accent,
                  String prootUrl, long prootSizeMb,
                  String qemuUrl, String qemuFormat, String qemuUser, String qemuPassword,
                  boolean qemuNeedsSeed, long qemuSizeMb) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.emoji = emoji;
        this.accent = accent;
        this.prootUrl = prootUrl;
        this.prootSizeMb = prootSizeMb;
        this.qemuUrl = qemuUrl;
        this.qemuFormat = qemuFormat;
        this.qemuUser = qemuUser;
        this.qemuPassword = qemuPassword;
        this.qemuNeedsSeed = qemuNeedsSeed;
        this.qemuSizeMb = qemuSizeMb;
    }
}
