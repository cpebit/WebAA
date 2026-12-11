package it.cpeb.teslaa.tethering;

import static android.content.Context.WIFI_SERVICE;

import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.util.Log;

import androidx.preference.PreferenceManager;

import com.topjohnwu.superuser.ipc.RootService;

import java.lang.reflect.Method;

public class MyTether {

    private static MyOreoWifiManager mMyOreoWifiManager;
    private final static String TAG = "HU-Tether";

    private static RootTetherConnector rootTetherConnector;

    public static void configureHotspot(String name, String password, Context context, boolean forced) {
        WifiConfiguration apConfig = new WifiConfiguration();
        apConfig.SSID = name;
        apConfig.preSharedKey = password;
        apConfig.allowedKeyManagement.clear();
        apConfig.allowedKeyManagement.set(4);

        if (PreferenceManager.getDefaultSharedPreferences(context).getBoolean("hotspot_autoconfig", true) || forced)
            try {
                WifiManager wifiManager = (WifiManager) context.getApplicationContext().getSystemService(WIFI_SERVICE);
                Method setConfigMethod = wifiManager.getClass().getMethod("setWifiApConfiguration", WifiConfiguration.class);
                boolean status = (boolean) setConfigMethod.invoke(wifiManager, apConfig);
                Log.d(TAG, "setWifiApConfiguration - success? " + status);
            } catch (Exception e) {
                Log.e(TAG, "Error in configureHotspot");
                e.printStackTrace();
            }
    }

    public static void startTether(final Context context, boolean enabled) {
        WifiManager wifiManager = (WifiManager) context.getApplicationContext().getSystemService(WIFI_SERVICE);
        assert wifiManager != null;
        if (enabled && wifiManager != null)
            wifiManager.setWifiEnabled(false);

        // minSdk is 26: the former pre-O root/reflection branch is unreachable.
        hotspotOreo(context.getApplicationContext(), enabled);
    }

    private static void hotspotOreo(Context context, boolean turnOn) {
        boolean rootWifi = PreferenceManager.getDefaultSharedPreferences(context).getBoolean("rootwifi", false);
        if (rootWifi) {
            rootHotspotOreo(context, turnOn);
            return;
        }

        if (mMyOreoWifiManager == null) {
            mMyOreoWifiManager = new MyOreoWifiManager(context);
        }

        if (turnOn) {

            //this dont work
            MyOnStartTetheringCallback callback = new MyOnStartTetheringCallback() {
                @Override
                public void onTetheringStarted() {
                    Log.d(TAG, "Tethering Starterd");
                }

                @Override
                public void onTetheringFailed() {
                    Log.d(TAG, "Tethering failed");
                }
            };

            mMyOreoWifiManager.startTethering(callback, null);
        } else {
            mMyOreoWifiManager.stopTethering();

        }
    }

    private static void rootHotspotOreo(Context context, boolean turnOn) {
        if(rootTetherConnector == null){
            rootTetherConnector = new RootTetherConnector(turnOn);
            Intent intent = new Intent(context, RootTetherService.class);
            RootService.bind(intent, rootTetherConnector);
        } else {
            if(turnOn){
                rootTetherConnector.startTether();
            } else {
                rootTetherConnector.stopTether();
            }
        }
    }
}
