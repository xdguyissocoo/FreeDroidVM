package com.freedroid.vm;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private VmManager dm;
    private ListView listView;
    private TextView statusText;
    private final List<Distro> items = DistroCatalog.all();
    private BaseAdapter adapter;
    private SharedPreferences prefs;

    private Spinner spinRam;
    private Spinner spinCpus;
    private CheckBox chkKeyboard;
    private CheckBox chkRightClick;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        dm = new VmManager(this);
        prefs = getSharedPreferences("freedroidvm", Context.MODE_PRIVATE);

        listView = findViewById(R.id.distro_list);
        statusText = findViewById(R.id.status_text);

        spinRam = findViewById(R.id.spin_ram);
        spinCpus = findViewById(R.id.spin_cpus);
        chkKeyboard = findViewById(R.id.chk_keyboard);
        chkRightClick = findViewById(R.id.chk_rightclick);

        String[] rams = {"512 MB", "1024 MB", "1536 MB", "2048 MB", "3072 MB", "4096 MB"};
        String[] cpus = {"1 CPU", "2 CPUs", "4 CPUs"};
        spinRam.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, rams));
        spinCpus.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, cpus));
        spinRam.setSelection(prefs.getInt("ram_idx", 1));
        spinCpus.setSelection(prefs.getInt("cpus_idx", 1));
        chkKeyboard.setChecked(prefs.getBoolean("keyboard", true));
        chkRightClick.setChecked(prefs.getBoolean("rightclick", false));

        findViewById(R.id.btn_install).setOnClickListener(v -> {
            Intent i = new Intent(this, InstallActivity.class);
            i.putExtra("engine", "container");
            startActivity(i);
        });
        findViewById(R.id.btn_import_vm).setOnClickListener(v -> {
            Intent i = new Intent(this, InstallActivity.class);
            i.putExtra("engine", "vm");
            startActivity(i);
        });

        adapter = new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Object getItem(int position) { return items.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = LayoutInflater.from(MainActivity.this).inflate(R.layout.item_distro, parent, false);
                }
                Distro d = items.get(position);
                boolean hasContainer = dm.isInstalled(d.id);
                boolean hasVm = dm.isVmInstalled(d.id);

                ((TextView) convertView.findViewById(R.id.distro_icon)).setText(d.emoji);
                ((TextView) convertView.findViewById(R.id.distro_name)).setText(d.name);
                ((TextView) convertView.findViewById(R.id.distro_meta)).setText(d.description);

                String cState = hasContainer
                    ? "Container: " + VmManager.humanSize(VmManager.dirSize(dm.rootfsDir(d.id)))
                    : "Container: not installed";
                String vState = hasVm
                    ? "QEMU VM: " + VmManager.humanSize(VmManager.dirSize(dm.vmDir(d.id)))
                    : "QEMU VM: not downloaded (~" + d.qemuSizeMb + " MB)";
                ((TextView) convertView.findViewById(R.id.distro_status)).setText(cState + "   |   " + vState);

                Button vm = convertView.findViewById(R.id.btn_vm);
                Button shell = convertView.findViewById(R.id.btn_shell);
                Button desktop = convertView.findViewById(R.id.btn_desktop);
                Button remove = convertView.findViewById(R.id.btn_remove);

                vm.setText(hasVm ? "Boot VM" : "Get VM");
                shell.setEnabled(hasContainer);
                desktop.setEnabled(hasContainer);
                vm.setEnabled(true);

                vm.setOnClickListener(v -> {
                    if (hasVm) bootVm(d);
                    else openInstall("vm");
                });
                shell.setOnClickListener(v -> openShell(d));
                desktop.setOnClickListener(v -> openDesktop(d));
                remove.setOnClickListener(v -> confirmRemove(d, hasContainer, hasVm));
                return convertView;
            }
        };
        listView.setAdapter(adapter);
        refresh();
    }

    private void savePrefs() {
        prefs.edit()
            .putInt("ram_idx", spinRam.getSelectedItemPosition())
            .putInt("cpus_idx", spinCpus.getSelectedItemPosition())
            .putBoolean("keyboard", chkKeyboard.isChecked())
            .putBoolean("rightclick", chkRightClick.isChecked())
            .apply();
    }

    private int ramMb() {
        String s = (String) spinRam.getSelectedItem();
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); } catch (Throwable t) { return 1024; }
    }

    private int cpus() {
        String s = (String) spinCpus.getSelectedItem();
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); } catch (Throwable t) { return 2; }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        savePrefs();
    }

    private void openInstall(String engine) {
        Intent i = new Intent(this, InstallActivity.class);
        i.putExtra("engine", engine);
        startActivity(i);
    }

    private void refresh() {
        adapter.notifyDataSetChanged();
        int c = 0, v = 0;
        for (Distro d : items) {
            if (dm.isInstalled(d.id)) c++;
            if (dm.isVmInstalled(d.id)) v++;
        }
        statusText.setText("Your systems  —  " + c + " containers, " + v + " QEMU VMs");
    }

    private void bootVm(Distro d) {
        savePrefs();
        Intent i = new Intent(this, DisplayActivity.class);
        i.putExtra("mode", "vm");
        i.putExtra("distro_id", d.id);
        i.putExtra("distro_name", d.name);
        i.putExtra("ram_mb", ramMb());
        i.putExtra("cpus", cpus());
        i.putExtra("keyboard", chkKeyboard.isChecked());
        i.putExtra("rightclick", chkRightClick.isChecked());
        i.putExtra("user", d.qemuUser);
        i.putExtra("password", d.qemuPassword);
        startActivity(i);
    }

    private void openShell(Distro d) {
        savePrefs();
        Intent i = new Intent(this, TerminalActivity.class);
        i.putExtra("mode", "proot");
        i.putExtra("distro_id", d.id);
        i.putExtra("distro_name", d.name);
        i.putExtra("keyboard", chkKeyboard.isChecked());
        startActivity(i);
    }

    private void openDesktop(Distro d) {
        savePrefs();
        Intent i = new Intent(this, DisplayActivity.class);
        i.putExtra("mode", "proot");
        i.putExtra("distro_id", d.id);
        i.putExtra("distro_name", d.name);
        i.putExtra("keyboard", chkKeyboard.isChecked());
        i.putExtra("rightclick", chkRightClick.isChecked());
        startActivity(i);
    }

    private void confirmRemove(Distro d, boolean hasContainer, boolean hasVm) {
        if (!hasContainer && !hasVm) {
            openInstall("container");
            return;
        }
        String msg = "Delete installed data for " + d.name + "?\n";
        if (hasContainer) msg += "\n• Container rootfs (" + VmManager.humanSize(VmManager.dirSize(dm.rootfsDir(d.id))) + ")";
        if (hasVm) msg += "\n• QEMU disk image (" + VmManager.humanSize(VmManager.dirSize(dm.vmDir(d.id))) + ")";
        new AlertDialog.Builder(this)
            .setTitle("Remove " + d.name + "?")
            .setMessage(msg + "\n\nThis cannot be undone.")
            .setPositiveButton("Remove", (dialog, which) -> {
                Toast.makeText(this, "Removing " + d.name + "...", Toast.LENGTH_SHORT).show();
                new Thread(() -> {
                    if (hasContainer) dm.deleteRecursive(dm.distroDir(d.id));
                    if (hasVm) dm.deleteRecursive(dm.vmDir(d.id));
                    runOnUiThread(this::refresh);
                }).start();
            })
            .setNeutralButton("Install/Get", (dialog, which) -> openInstall(hasVm && !hasContainer ? "vm" : "container"))
            .setNegativeButton("Cancel", null)
            .show();
    }
}
