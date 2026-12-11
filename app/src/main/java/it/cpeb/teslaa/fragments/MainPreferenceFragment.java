package it.cpeb.teslaa.fragments;


import android.Manifest;
import android.app.Activity;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.preference.MultiSelectListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;

import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import it.cpeb.teslaa.R;
import it.cpeb.teslaa.TransporterService;
import it.cpeb.teslaa.helpers.EmptyListPreference;
import it.cpeb.teslaa.helpers.SettingConsts;


public class MainPreferenceFragment extends PreferenceFragmentCompat implements SharedPreferences.OnSharedPreferenceChangeListener {

    private static final int REQUEST_ENABLE_BT = 90;
    private Preference bluetoothDevicesPreference;
    private boolean importHeadunit;
    private final ActivityResultLauncher<String> qrImagePicker =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri == null || !isAdded()) return;
                Context app = requireContext().getApplicationContext();
                new Thread(() -> {
                    String value = it.cpeb.teslaa.services.BrowserPairing.decode(app, uri);
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                        if (isAdded()) it.cpeb.teslaa.services.BrowserPairing.confirm(requireActivity(), value);
                    });
                }, "WebAA-qr-image").start();
            });

    private void scanBrowserQr() {
        com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions options =
                new com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                        .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE).build();
        try {
            com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(requireContext(), options)
                    .startScan().addOnSuccessListener(barcode -> {
                        if (isAdded()) it.cpeb.teslaa.services.BrowserPairing.confirm(requireActivity(), barcode.getRawValue());
                    }).addOnFailureListener(error -> showQrCameraError());
        } catch (RuntimeException unavailable) {
            showQrCameraError();
        }
    }

    private void showQrCameraError() {
        if (isAdded()) android.widget.Toast.makeText(requireContext(), R.string.browser_qr_camera_error,
                android.widget.Toast.LENGTH_LONG).show();
    }
    private final ActivityResultLauncher<String[]> certificatePicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null || getContext() == null) return;
                final Context context = requireContext().getApplicationContext();
                final boolean headunit = importHeadunit;
                new Thread(() -> {
                    String message;
                    try {
                        try (java.io.InputStream stream = context.getContentResolver().openInputStream(uri)) {
                            if (stream == null) throw new java.io.IOException("Cannot open file");
                            it.cpeb.teslaa.sslhelpers.CertManager.importIdentity(context, stream, headunit);
                        }
                        message = headunit ? "Android Auto identity imported" : "Browser TLS identity imported";
                    } catch (Exception error) {
                        message = "Certificate import failed: " + error.getClass().getSimpleName();
                    }
                    final String result = message;
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                        android.widget.Toast.makeText(context, result, android.widget.Toast.LENGTH_LONG).show();
                        if (isAdded()) refreshCredentialSummaries();
                    });
                }, "WebAA-cert-import").start();
            });


    private void showBrowserTrustRemoval() {
        Context context = requireContext();
        java.util.List<String> cars = new java.util.ArrayList<>(
                it.cpeb.teslaa.services.BrowserTrust.pairedCars(context));
        java.util.Collections.sort(cars);
        if (cars.isEmpty()) {
            android.widget.Toast.makeText(context, R.string.browser_no_paired, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[cars.size()];
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        for (int i = 0; i < cars.size(); i++) {
            String address = cars.get(i);
            labels[i] = address;
            try {
                if (adapter != null && (Build.VERSION.SDK_INT < 31 ||
                        ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
                                == PackageManager.PERMISSION_GRANTED)) {
                    String name = adapter.getRemoteDevice(address).getName();
                    if (name != null && !name.isBlank()) labels[i] = name + " (" + address + ")";
                }
            } catch (SecurityException revoked) {
                // Keep the address as a label.
            } catch (IllegalArgumentException invalidAddress) { /* Existing stored key remains removable. */ }
        }
        new MaterialAlertDialogBuilder(context).setTitle(R.string.browser_forget_title)
                .setItems(labels, (dialog, which) -> {
                    boolean forgotten = it.cpeb.teslaa.services.BrowserTrust.forget(context, cars.get(which));
                    android.widget.Toast.makeText(context,
                            forgotten ? R.string.browser_forget_done : R.string.browser_forget_busy,
                            android.widget.Toast.LENGTH_SHORT).show();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    // One set of preference objects: reveal or hide their existing rows.
    private final java.util.Set<String> expandedSections = new java.util.HashSet<>();

    private void bindSection(String key, int title, boolean available, Bundle saved, String... children) {
        Preference header = findPreference(key);
        java.util.ArrayList<String> restored = saved == null ? null : saved.getStringArrayList("expanded_sections");
        if (restored != null && restored.contains(key)) expandedSections.add(key);
        if (!available) expandedSections.remove(key);
        header.setVisible(available);
        String label = getString(title);
        Runnable render = () -> {
            boolean open = available && expandedSections.contains(key);
            header.setTitle(label + (open ? "  ▴" : "  ▾"));
            header.setSummary(open ? R.string.ui_section_collapse : R.string.ui_section_expand);
            for (String child : children) {
                Preference row = findPreference(child);
                if (row != null) row.setVisible(open);
            }
        };
        header.setOnPreferenceClickListener(row -> {
            if (!expandedSections.add(key)) expandedSections.remove(key);
            render.run();
            return true;
        });
        render.run();
    }

    @Override public void onSaveInstanceState(@NonNull Bundle state) {
        super.onSaveInstanceState(state);
        state.putStringArrayList("expanded_sections", new java.util.ArrayList<>(expandedSections));
    }

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.preferences, rootKey);
        androidx.preference.EditTextPreference renewal = findPreference(SettingConsts.CRT_URL_KEY);
        if (renewal != null) renewal.setSummaryProvider(preference -> {
            String endpoint = it.cpeb.teslaa.sslhelpers.CertManager.renewalUrl(requireContext());
            return endpoint.isEmpty() ? getString(androidx.preference.R.string.not_set) : endpoint;
        });
    }

    @Override
    @SuppressWarnings("unchecked")
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        LinearLayout v = (LinearLayout) super.onCreateView(inflater, container, savedInstanceState);


        PreferenceScreen preferenceScreen = getPreferenceScreen();
        bluetoothDevicesPreference = preferenceScreen.findPreference("selected_bluetooth_devices");
        androidx.preference.ListPreference language = findPreference("app_language");
        language.setValue(it.cpeb.teslaa.session.SessionLanguage.current(requireContext()));
        language.setOnPreferenceChangeListener((preference, value) -> {
            it.cpeb.teslaa.session.SessionLanguage.select(value.toString());
            return true;
        });
        findPreference("automation_setup").setOnPreferenceClickListener(preference -> {
            startActivity(new Intent(requireContext(), it.cpeb.teslaa.accessibility.AaAccessibilitySetupActivity.class));
            return true;
        });
        bindSection("section_display", R.string.ui_display, true, savedInstanceState, "display_profile", "display_follow_car", "dpi", "resolution");
        bindSection("section_audio", R.string.ui_audio, true, savedInstanceState, "useBT");
        bindSection("section_automation", R.string.ui_automation_group, true, savedInstanceState, "automation_setup", "hotspot_enable_on_start", "hotspot_disable_on_stop");
        bindSection("section_network", R.string.ui_network, true, savedInstanceState, "pair_browser", "scan_browser_qr", "scan_browser_image", "forget_browser", "usevpn");
        bindSection("advanced_options", R.string.ui_advanced, it.cpeb.teslaa.MainActivity.advancedSettingsVisible(), savedInstanceState, "import_aa_cert", "import_browser_cert", "crt_url", "local_headunit", "rootwifi", "rootconnectivity", "showdebug");
        bindDisplayProfiles();
        androidx.preference.SwitchPreferenceCompat trust = findPreference("trusted_browser_only");
        androidx.preference.SwitchPreferenceCompat follow = findPreference("display_follow_car");
        follow.setEnabled(!trust.isChecked());
        trust.setOnPreferenceChangeListener((preference, value) -> {
            boolean required = Boolean.TRUE.equals(value);
            if (required) follow.setChecked(true);
            follow.setEnabled(!required);
            return true;
        });
        Preference pairing = findPreference("pair_browser");
        pairing.setOnPreferenceClickListener(preference -> {
            it.cpeb.teslaa.session.SessionController.Snapshot s =
                    it.cpeb.teslaa.session.SessionRuntime.controller().snapshot();
            String code = s.state == it.cpeb.teslaa.session.SessionController.State.STARTING && s.browserHttpAt < 0
                    ? it.cpeb.teslaa.services.BrowserTrust.issueCode(s.generation) : null;
            new MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.browser_pair_title)
                    .setMessage(code == null ? getString(R.string.browser_pair_unavailable)
                            : getString(R.string.browser_pair_code, code))
                    .setPositiveButton(android.R.string.ok, null).show();
            return true;
        });
        findPreference("scan_browser_qr").setOnPreferenceClickListener(preference -> {
            scanBrowserQr();
            return true;
        });
        findPreference("scan_browser_image").setOnPreferenceClickListener(preference -> {
            qrImagePicker.launch("image/*");
            return true;
        });
        findPreference("forget_browser").setOnPreferenceClickListener(preference -> {
            showBrowserTrustRemoval();
            return true;
        });

        if (bluetoothDevicesPreference != null) {

            bluetoothDevicesPreference.setOnPreferenceClickListener(preference -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    if (ActivityCompat.checkSelfPermission(getContext(), Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        Uri uri = Uri.fromParts("package", getContext().getPackageName(), null);
                        intent.setData(uri);
                        startActivity(intent);
                        return false;
                    } else
                        tryPopulateBluetoothDevices((EmptyListPreference) preference);
                return true;

            });


            bluetoothDevicesPreference.setOnPreferenceChangeListener((preference, newValue) -> {
                EmptyListPreference bluetoothDevicesPref = (EmptyListPreference) preference;
                bluetoothDevicesPref.setValues((Set<String>) newValue);
                setBluetoothDevicesSummary(bluetoothDevicesPref);
                bindDisplayProfiles();
                return true;
            });


        }


        Preference aaCert = preferenceScreen.findPreference("import_aa_cert");
        if (aaCert != null) aaCert.setOnPreferenceClickListener(pref -> {
            importHeadunit = true;
            certificatePicker.launch(new String[]{"*/*"});
            return true;
        });
        Preference browserCert = preferenceScreen.findPreference("import_browser_cert");
        if (browserCert != null) browserCert.setOnPreferenceClickListener(pref -> {
            importHeadunit = false;
            certificatePicker.launch(new String[]{"*/*"});
            return true;
        });
        updateNoVpnString();
        return v;
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshCredentialSummaries();
        PreferenceScreen preferenceScreen = getPreferenceScreen();

        MultiSelectListPreference bluetoothDevices = preferenceScreen.findPreference("selected_bluetooth_devices");
        tryPopulateBluetoothDevices((EmptyListPreference) bluetoothDevicesPreference);
        setBluetoothDevicesSummary(bluetoothDevices);
        updatePermissionsStatusPreference();
        bindDisplayProfiles();


    }


    private void refreshCredentialSummaries() {
        Preference aa = findPreference("import_aa_cert");
        Preference browser = findPreference("import_browser_cert");
        if (aa != null) aa.setSummary(getString(it.cpeb.teslaa.sslhelpers.sslEngineBuilder.hasAaIdentity(requireContext())
                ? R.string.credential_present : R.string.credential_missing) + "\n" + getString(R.string.import_aa_cert_summary));
        if (browser != null) browser.setSummary(getString(it.cpeb.teslaa.sslhelpers.CertManager.hasBrowserIdentity(requireContext())
                ? R.string.credential_present : R.string.credential_missing) + "\n" + getString(R.string.import_browser_cert_summary));
    }

    protected void updatePermissionsStatusPreference() {
        Preference permission = findPreference("permissions_status");
        if (permission == null) return;
        boolean granted = it.cpeb.teslaa.session.PermissionSetupActivity.missingRuntime(requireContext()).length == 0;
        permission.setTitle(granted ? R.string.status_all_permissions_granted : R.string.status_denied_permissions);
        permission.setIcon(granted ? R.drawable.ic_green_done_24 : R.drawable.ic_red_report_problem_24);
        permission.setOnPreferenceClickListener(p -> {
            startActivity(new Intent(requireContext(), it.cpeb.teslaa.session.PermissionSetupActivity.class));
            return true;
        });
    }

    private void bindDisplayProfiles() {
        SharedPreferences prefs = getPreferenceManager().getSharedPreferences();
        androidx.preference.ListPreference profile = findPreference("display_profile");
        androidx.preference.ListPreference mode = findPreference("resolution");
        androidx.preference.ListPreference dpi = findPreference("dpi");
        if (profile == null || mode == null || dpi == null) return;
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<String> values = new java.util.ArrayList<>();
        labels.add(getString(R.string.display_default)); values.add("default");
        java.util.Set<String> cars = prefs.getStringSet("selected_bluetooth_devices", java.util.Collections.emptySet());
        java.util.Map<String,String> names = new java.util.HashMap<>();
        try {
            android.bluetooth.BluetoothManager manager = requireContext().getSystemService(android.bluetooth.BluetoothManager.class);
            if (manager != null && manager.getAdapter() != null
                    && (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                        || ActivityCompat.checkSelfPermission(requireContext(), Manifest.permission.BLUETOOTH_CONNECT)
                            == PackageManager.PERMISSION_GRANTED)) {
                for (android.bluetooth.BluetoothDevice car : manager.getAdapter().getBondedDevices())
                    names.put(car.getAddress(), car.getName());
            }
        } catch (SecurityException denied) { /* Permission can be revoked during lookup. Keep saved profiles usable. */ }
        catch (RuntimeException unavailable) { /* Keep saved profiles usable. */ }
        java.util.Set<String> available = new java.util.TreeSet<>(cars);
        String selected = it.cpeb.teslaa.helpers.video.DisplaySettings.profile(prefs);
        if (!"default".equals(selected)) available.add(selected);
        for (String car : available) { values.add(car); labels.add(names.get(car) == null ? car : names.get(car)); }
        profile.setEntries(labels.toArray(new String[0]));
        profile.setEntryValues(values.toArray(new String[0]));
        profile.setValue(selected);
        mode.setPersistent(false);
        mode.setValue(it.cpeb.teslaa.helpers.video.DisplaySettings.mode(prefs));
        dpi.setPersistent(false);
        bindDpiOptions(dpi, prefs);
        dpi.setSummaryProvider(preference -> {
            int selectedDpi = it.cpeb.teslaa.helpers.video.DisplaySettings.dpi(prefs);
            it.cpeb.teslaa.helpers.video.DisplaySettings.Snapshot active =
                    it.cpeb.teslaa.helpers.video.DisplaySettings.active();
            if (active != null && active.profile.equals(it.cpeb.teslaa.helpers.video.DisplaySettings.profile(prefs))
                    && active.dpi != selectedDpi)
                return getString(R.string.display_dpi_pending, selectedDpi, active.dpi);
            return it.cpeb.teslaa.helpers.video.DisplaySettings.dpiPreference(prefs)
                    == it.cpeb.teslaa.helpers.video.DisplaySettings.AUTO_DPI
                    ? getString(R.string.display_dpi_auto_value, selectedDpi)
                    : getString(R.string.display_dpi_value, selectedDpi);
        });
        mode.setOnPreferenceChangeListener((preference, value) -> {
            it.cpeb.teslaa.helpers.video.DisplaySettings.mode(prefs, value.toString()); return true;
        });
        dpi.setOnPreferenceChangeListener((preference, value) -> {
            it.cpeb.teslaa.session.SessionController controller = it.cpeb.teslaa.session.SessionRuntime.controller();
            if (controller.snapshot().state == it.cpeb.teslaa.session.SessionController.State.STARTING
                    && controller.projectionRevision() > 0) return false;
            it.cpeb.teslaa.helpers.video.DisplaySettings.dpi(prefs, Integer.parseInt(value.toString()));
            TransporterService.applySavedDpi(requireContext());
            return true;
        });
        profile.setOnPreferenceChangeListener((preference, value) -> {
            prefs.edit().putString("display_profile", value.toString()).apply();
            mode.setValue(it.cpeb.teslaa.helpers.video.DisplaySettings.mode(prefs));
            bindDpiOptions(dpi, prefs);
            return true;
        });
    }

    private void bindDpiOptions(androidx.preference.ListPreference dpi, SharedPreferences prefs) {
        int selected = it.cpeb.teslaa.helpers.video.DisplaySettings.dpiPreference(prefs);
        java.util.SortedSet<Integer> options = new java.util.TreeSet<>();
        options.add(it.cpeb.teslaa.helpers.video.DisplaySettings.AUTO_DPI);
        for (int value = it.cpeb.teslaa.helpers.video.DisplaySettings.MIN_DPI;
                value <= it.cpeb.teslaa.helpers.video.DisplaySettings.MAX_DPI; value += 5)
            options.add(value);
        // Keep existing values from the old 1-DPI slider without rounding.
        options.add(selected);
        String[] labels = new String[options.size()];
        String[] values = new String[options.size()];
        int index = 0;
        for (int value : options) {
            labels[index] = value == it.cpeb.teslaa.helpers.video.DisplaySettings.AUTO_DPI
                    ? getString(R.string.display_dpi_auto)
                    : getString(R.string.display_dpi_value, value);
            values[index++] = Integer.toString(value);
        }
        dpi.setEntries(labels);
        dpi.setEntryValues(values);
        dpi.setValue(Integer.toString(selected));
    }

    protected void tryPopulateBluetoothDevices(MultiSelectListPreference preference) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ActivityCompat.checkSelfPermission(getContext(), Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return;
        }


        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null && !adapter.isEnabled()) {
            Intent intentOpenBluetoothSettings = new Intent();
            intentOpenBluetoothSettings.setAction(BluetoothAdapter.ACTION_REQUEST_ENABLE);
            startActivityForResult(intentOpenBluetoothSettings, REQUEST_ENABLE_BT);
            return;
        }
        if (adapter.getBondedDevices() == null || adapter.getBondedDevices().isEmpty()) {
            String[] entries = new String[1];
            String[] entryValues = new String[1];
            entries[0] = "NO DEVICES";
            entryValues[0] = null;
        }
        String[] entries = new String[adapter.getBondedDevices().size()];
        String[] entryValues = new String[adapter.getBondedDevices().size()];
        int i = 0;
        for (BluetoothDevice dev : adapter.getBondedDevices()) {
            if (dev.getName() == null || "".equalsIgnoreCase(dev.getName()))
                entries[i] = "UNKNOWN";
            else
                entries[i] = dev.getName();
            entryValues[i] = dev.getAddress();
            i++;
        }


        preference.setEntries(entries);
        preference.setEntryValues(entryValues);

    }

    protected void setBluetoothDevicesSummary(MultiSelectListPreference bluetoothDevices) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            if (ActivityCompat.checkSelfPermission(getContext(), Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                bluetoothDevices.setSummary(R.string.nobt);
                return;
            }

        if (adapter == null || !adapter.isEnabled()) {
            bluetoothDevices.setSummary(R.string.settings_bluetooth_selected_bluetooth_devices_turn_on);
            return;
        }
        if (bluetoothDevices != null) {
            Set<String> values = bluetoothDevices.getValues().stream()
                    .filter(v -> !v.equalsIgnoreCase("")).collect(Collectors.toSet());

            if (values.size() > 0) {
                bluetoothDevices.setSummary(values.stream()
                        .map(v -> {
                            int indexOfValue = bluetoothDevices.findIndexOfValue(v);
                            if (indexOfValue >= 0) {
                                return bluetoothDevices.getEntries()[indexOfValue];
                            }
                            return getString(R.string.settings_bluetooth_selected_bluetooth_devices_forgotten_device);
                        }).collect(Collectors.joining(", ")));
            } else {
                bluetoothDevices.setSummary(R.string.settings_bluetooth_selected_bluetooth_devices_description);
            }
        }
    }


    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_ENABLE_BT && resultCode == Activity.RESULT_OK) {
            PreferenceScreen preferenceScreen = getPreferenceScreen();
            MultiSelectListPreference bluetoothDevices = preferenceScreen.findPreference("selected_bluetooth_devices");
            tryPopulateBluetoothDevices(bluetoothDevices);
        }
    }

    private void updateNoVpnString() {
        Preference useVpnPref = getPreferenceScreen().findPreference("usevpn");
        if(useVpnPref != null){
            String apiIp = Objects.requireNonNull(getPreferenceManager().getSharedPreferences()).getString(SettingConsts.API_IP_KEY, SettingConsts.DEFAULT_API_IP);
            useVpnPref.setSummary(getString(R.string.novpn, apiIp));
        }
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, @Nullable String key) {
        if(key != null && key.equals(SettingConsts.API_IP_KEY)){
            updateNoVpnString();
        }
    }
}