package it.cpeb.teslaa.services;

import android.content.Intent;
import androidx.preference.PreferenceManager;
import it.cpeb.teslaa.session.SessionRuntime;

/** First stage of the reference VPN path; route/filter values remain unchanged. */
public class MyVpnService extends OwnedVpnService {
    private volatile boolean handingOff;
    @Override protected Builder configure(Builder builder) throws Exception {
        handingOff = false;
        String address = PreferenceManager.getDefaultSharedPreferences(this).getString(it.cpeb.teslaa.helpers.SettingConsts.API_IP_KEY, it.cpeb.teslaa.helpers.SettingConsts.DEFAULT_API_IP);
        return builder.setSession("MyVPNService").addAddress(address, 24).addDnsServer("8.8.8.8")
            .addAllowedApplication("android.net.ConnectivityManager").addRoute("0.0.0.0", 24);
    }
    @Override protected int tunnelPort() { return 8087; }
    @Override protected boolean expectedRevoke() { return handingOff; }
    @Override protected void established(long owner) {
        handingOff = true;
        startService(new Intent(this, NewVpnService.class).putExtra(SessionRuntime.EXTRA_GENERATION, owner));
    }
}
