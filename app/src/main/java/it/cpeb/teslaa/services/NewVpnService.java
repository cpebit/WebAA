package it.cpeb.teslaa.services;

/** Second stage of the reference VPN path; requires device parity validation. */
public class NewVpnService extends OwnedVpnService {
    @Override protected Builder configure(Builder builder) throws Exception {
        return builder.setSession("MyVPNService_2").addAddress("94.23.203.112", 24).addDnsServer("8.8.8.8")
            .addAllowedApplication("android.net.ConnectivityManager").addRoute("0.0.0.0", 0);
    }
    @Override protected int tunnelPort() { return 8089; }
    @Override protected void established(long owner) {
        it.cpeb.teslaa.session.SessionRuntime.controller().vpn(owner, true);
    }
    @Override public void onDestroy() {
        it.cpeb.teslaa.session.SessionRuntime.controller().vpn(generation, false);
        super.onDestroy();
    }
}
