package com.freedroid.vm;

public class Pty {
    static {
        System.loadLibrary("distrodroid");
    }

    // returns [masterFd, pid] or null
    public static native int[] create(String[] cmd, String[] envp, String cwd, int rows, int cols);
    public static native int write(int fd, byte[] data, int off, int len);
    public static native byte[] read(int fd, int maxLen);
    public static native void resize(int fd, int rows, int cols);
    public static native int waitpid(int pid);
    public static native void close(int fd);
    public static native void kill(int pid, int sig);
}
