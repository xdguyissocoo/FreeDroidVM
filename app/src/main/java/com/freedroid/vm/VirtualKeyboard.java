package com.freedroid.vm;

import android.app.Activity;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import java.nio.charset.StandardCharsets;

/**
 * Built-in on-screen keyboard for both PTY terminals and VNC/QEMU displays.
 * Works entirely with touch — no dependency on the Android system keyboard.
 */
public class VirtualKeyboard {
    public interface TerminalSink {
        void sendBytes(byte[] bytes);
    }
    public interface VncSink {
        void sendKey(int keysym, String code, Boolean down);
        void sendCtrlAltDel();
    }

    private final Activity activity;
    private final LinearLayout root;
    private final boolean vncMode;
    private final TerminalSink termSink;
    private final VncSink vncSink;

    private boolean ctrlArmed = false;
    private boolean altArmed = false;
    private boolean shiftArmed = false;
    private Button ctrlBtn, altBtn, shiftBtn;

    public VirtualKeyboard(Activity activity, LinearLayout container, TerminalSink termSink, VncSink vncSink) {
        this.activity = activity;
        this.root = container;
        this.termSink = termSink;
        this.vncSink = vncSink;
        this.vncMode = vncSink != null;
        build();
    }

    private Button key(String label, int minWidthDp, boolean highlight, View.OnClickListener listener) {
        Button b = new Button(activity);
        b.setText(label);
        b.setTextSize(12f);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setPadding(2, 2, 2, 2);
        b.setMinWidth(dp(minWidthDp));
        b.setMinimumWidth(dp(minWidthDp));
        b.setMinHeight(dp(38));
        b.setMinimumHeight(dp(38));
        b.setBackgroundColor(highlight ? Color.parseColor("#7C3AED") : Color.parseColor("#242C3C"));
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        lp.setMargins(2, 2, 2, 2);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return (int) (v * activity.getResources().getDisplayMetrics().density + 0.5f);
    }

    private LinearLayout scrollRow() {
        HorizontalScrollView sv = new HorizontalScrollView(activity);
        sv.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        sv.addView(row, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        return row;
    }

    private void build() {
        root.removeAllViews();
        root.setBackgroundColor(Color.parseColor("#111621"));

        // Special keys row
        LinearLayout r0 = scrollRow();
        String[] specials = {"Esc", "Tab", "Ctrl", "Alt", "Shift", "F1", "F2", "F3", "F4", "F5", "F12",
                             "Home", "End", "PgUp", "PgDn", "Del", "↑", "↓", "←", "→"};
        for (String s : specials) {
            Button b = key(s, 42, false, v -> onSpecial(s));
            if ("Ctrl".equals(s)) ctrlBtn = b;
            if ("Alt".equals(s)) altBtn = b;
            if ("Shift".equals(s)) shiftBtn = b;
            r0.addView(b);
        }
        if (vncMode) {
            r0.addView(key("Ctrl+Alt+Del", 100, true, v -> vncSink.sendCtrlAltDel()));
        }

        // QWERTY rows
        String[] rows = {
            "1234567890-=\\",
            "qwertyuiop[]",
            "asdfghjkl;'",
            "zxcvbnm,./"
        };
        for (String row : rows) {
            LinearLayout r = scrollRow();
            if (row.startsWith("z")) {
                r.addView(key("⇧Shift", 66, false, v -> onSpecial("Shift")));
            }
            for (int i = 0; i < row.length(); i++) {
                final char c = row.charAt(i);
                r.addView(key(String.valueOf(c), 38, false, v -> onChar(c)));
            }
            if (row.startsWith("1")) r.addView(key("⌫", 48, false, v -> onSpecial("BackSpace")));
            else if (row.startsWith("a")) r.addView(key("↵", 48, true, v -> onSpecial("Return")));
            else if (row.startsWith("z")) {
                r.addView(key("⇧Shift", 66, false, v -> onSpecial("Shift")));
                r.addView(key("↵", 48, true, v -> onSpecial("Return")));
            }
        }

        // Bottom row: control keys + space + arrows
        LinearLayout rBot = scrollRow();
        rBot.addView(key("Ctrl", 56, false, v -> onSpecial("Ctrl")));
        rBot.addView(key("Alt", 50, false, v -> onSpecial("Alt")));
        rBot.addView(key("⇧", 44, false, v -> onSpecial("Shift")));
        rBot.addView(key("Space", 110, false, v -> onChar(' ')));
        rBot.addView(key("←", 44, false, v -> onSpecial("←")));
        rBot.addView(key("↓", 44, false, v -> onSpecial("↓")));
        rBot.addView(key("↑", 44, false, v -> onSpecial("↑")));
        rBot.addView(key("→", 44, false, v -> onSpecial("→")));
        rBot.addView(key("⌫", 48, false, v -> onSpecial("BackSpace")));
        rBot.addView(key("↵", 48, true, v -> onSpecial("Return")));
        rBot.addView(key("Esc", 48, false, v -> onSpecial("Esc")));
    }

    private void onSpecial(String name) {
        if ("Ctrl".equals(name)) { ctrlArmed = !ctrlArmed; updateArmed(); return; }
        if ("Alt".equals(name)) { altArmed = !altArmed; updateArmed(); return; }
        if ("Shift".equals(name) || "⇧Shift".equals(name) || "⇧".equals(name)) { shiftArmed = !shiftArmed; updateArmed(); return; }

        if (vncMode) {
            sendVncSpecial(name);
            return;
        }
        byte[] seq = terminalSequence(name);
        if (seq != null) termSink.sendBytes(seq);
    }

    private void updateArmed() {
        if (ctrlBtn != null) ctrlBtn.setBackgroundColor(ctrlArmed ? Color.parseColor("#16A34A") : Color.parseColor("#242C3C"));
        if (altBtn != null) altBtn.setBackgroundColor(altArmed ? Color.parseColor("#EA580C") : Color.parseColor("#242C3C"));
        if (shiftBtn != null) shiftBtn.setBackgroundColor(shiftArmed ? Color.parseColor("#2563EB") : Color.parseColor("#242C3C"));
    }

    private void onChar(char c) {
        boolean upper = shiftArmed || Character.isUpperCase(c);
        char out = upper ? Character.toUpperCase(c) : c;
        if (vncMode) {
            int keysym = (int) out;
            String code = codeFor(out);
            if (ctrlArmed) vncSink.sendKey(0xffe3, "ControlLeft", true);
            if (altArmed) vncSink.sendKey(0xffe9, "AltLeft", true);
            if (shiftArmed && !upper) vncSink.sendKey(0xffe1, "ShiftLeft", true);
            vncSink.sendKey(keysym, code, null);
            if (shiftArmed && !upper) vncSink.sendKey(0xffe1, "ShiftLeft", false);
            if (altArmed) vncSink.sendKey(0xffe9, "AltLeft", false);
            if (ctrlArmed) vncSink.sendKey(0xffe3, "ControlLeft", false);
        } else {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            if (altArmed) bos.write(0x1b);
            if (ctrlArmed) {
                int control = controlByte(out);
                if (control >= 0) bos.write(control);
                else {
                    byte[] utf = String.valueOf(out).getBytes(StandardCharsets.UTF_8);
                    bos.write(utf, 0, utf.length);
                }
            } else {
                byte[] utf = String.valueOf(out).getBytes(StandardCharsets.UTF_8);
                bos.write(utf, 0, utf.length);
            }
            termSink.sendBytes(bos.toByteArray());
        }
        ctrlArmed = false;
        altArmed = false;
        shiftArmed = false;
        updateArmed();
    }

    private static int controlByte(char c) {
        char u = Character.toUpperCase(c);
        if (u >= 'A' && u <= 'Z') return u - '@';
        switch (c) {
            case '[': case '{': return 27;
            case '\\': case '|': return 28;
            case ']': case '}': return 29;
            case '^': case '~': return 30;
            case '_': return 31;
            case '@': return 0;
            case ' ': return 0;
            default: return -1;
        }
    }

    private static String codeFor(char c) {
        char u = Character.toUpperCase(c);
        if (u >= 'A' && u <= 'Z') return "Key" + u;
        if (c >= '0' && c <= '9') return "Digit" + c;
        switch (c) {
            case ' ': return "Space";
            case '-': return "Minus";
            case '=': return "Equal";
            case '[': return "BracketLeft";
            case ']': return "BracketRight";
            case '\\': return "Backslash";
            case ';': return "Semicolon";
            case '\'': return "Quote";
            case ',': return "Comma";
            case '.': return "Period";
            case '/': return "Slash";
            default: return "";
        }
    }

    private byte[] terminalSequence(String name) {
        if (ctrlArmed) {
            if ("Space".equals(name)) { ctrlArmed = false; updateArmed(); return new byte[]{0}; }
            byte[] c = terminalSequenceRaw(name);
            if (c != null && c.length == 1 && c[0] >= 'a' && c[0] <= 'z') {
                ctrlArmed = false; updateArmed();
                return new byte[]{(byte) (c[0] - 'a' + 1)};
            }
        }
        byte[] raw = terminalSequenceRaw(name);
        if (altArmed && raw != null) {
            byte[] out = new byte[raw.length + 1];
            out[0] = 0x1b;
            System.arraycopy(raw, 0, out, 1, raw.length);
            altArmed = false; updateArmed();
            return out;
        }
        ctrlArmed = false; altArmed = false; shiftArmed = false; updateArmed();
        return raw;
    }

    private static byte[] terminalSequenceRaw(String name) {
        switch (name) {
            case "Esc": return new byte[]{0x1b};
            case "Tab": return new byte[]{'\t'};
            case "Return": return new byte[]{'\r'};
            case "BackSpace": return new byte[]{0x7f};
            case "↑": return "\u001b[A".getBytes(StandardCharsets.UTF_8);
            case "↓": return "\u001b[B".getBytes(StandardCharsets.UTF_8);
            case "→": return "\u001b[C".getBytes(StandardCharsets.UTF_8);
            case "←": return "\u001b[D".getBytes(StandardCharsets.UTF_8);
            case "Home": return "\u001b[H".getBytes(StandardCharsets.UTF_8);
            case "End": return "\u001b[F".getBytes(StandardCharsets.UTF_8);
            case "PgUp": return "\u001b[5~".getBytes(StandardCharsets.UTF_8);
            case "PgDn": return "\u001b[6~".getBytes(StandardCharsets.UTF_8);
            case "Del": return "\u001b[3~".getBytes(StandardCharsets.UTF_8);
            case "F1": return "\u001bOP".getBytes(StandardCharsets.UTF_8);
            case "F2": return "\u001bOQ".getBytes(StandardCharsets.UTF_8);
            case "F3": return "\u001bOR".getBytes(StandardCharsets.UTF_8);
            case "F4": return "\u001bOS".getBytes(StandardCharsets.UTF_8);
            case "F5": return "\u001b[15~".getBytes(StandardCharsets.UTF_8);
            case "F12": return "\u001b[24~".getBytes(StandardCharsets.UTF_8);
            default: return null;
        }
    }

    private void sendVncSpecial(String name) {
        int sym = 0;
        String code = "";
        switch (name) {
            case "Esc": sym = 0xff1b; break;
            case "Tab": sym = 0xff09; code = "Tab"; break;
            case "Return": sym = 0xff0d; code = "Enter"; break;
            case "BackSpace": sym = 0xff08; code = "Backspace"; break;
            case "Del": sym = 0xffff; code = "Delete"; break;
            case "Home": sym = 0xff50; code = "Home"; break;
            case "End": sym = 0xff57; code = "End"; break;
            case "PgUp": sym = 0xff55; code = "PageUp"; break;
            case "PgDn": sym = 0xff56; code = "PageDown"; break;
            case "↑": sym = 0xff52; code = "ArrowUp"; break;
            case "↓": sym = 0xff54; code = "ArrowDown"; break;
            case "←": sym = 0xff51; code = "ArrowLeft"; break;
            case "→": sym = 0xff53; code = "ArrowRight"; break;
            case "F1": sym = 0xffbe; code = "F1"; break;
            case "F2": sym = 0xffbf; code = "F2"; break;
            case "F3": sym = 0xffc0; code = "F3"; break;
            case "F4": sym = 0xffc1; code = "F4"; break;
            case "F5": sym = 0xffc2; code = "F5"; break;
            case "F12": sym = 0xffc9; code = "F12"; break;
            default: return;
        }
        if (ctrlArmed) vncSink.sendKey(0xffe3, "ControlLeft", true);
        if (altArmed) vncSink.sendKey(0xffe9, "AltLeft", true);
        vncSink.sendKey(sym, code, null);
        if (altArmed) vncSink.sendKey(0xffe9, "AltLeft", false);
        if (ctrlArmed) vncSink.sendKey(0xffe3, "ControlLeft", false);
        ctrlArmed = false;
        altArmed = false;
        shiftArmed = false;
        updateArmed();
    }
}
