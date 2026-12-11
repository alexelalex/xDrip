package com.eveningoutpost.dexdrip.tandem;

import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.utilitymodels.Inevitable;
import com.eveningoutpost.dexdrip.utilitymodels.Pref;

// Settings and lifecycle entry point for the Tandem pump IOB integration.
public class TandemEntry {

    public static final String PREF_BLE_ENABLED = "tandem_ble_enabled";
    public static final String PREF_PAIRING_CODE = "tandem_pairing_code";
    public static final String PREF_SHARE_TCONNECT = "tandem_share_tconnect";
    public static final String PREF_CONNECTION_MODE = "tandem_connection_mode";
    public static final String PREF_SOURCE_ENABLED = "tandem_source_enabled";
    public static final String PREF_SOURCE_EMAIL = "tandem_source_email";
    public static final String PREF_SOURCE_PASSWORD = "tandem_source_password";
    public static final String PREF_SOURCE_REGION = "tandem_source_region";

    public static volatile long started_at = -1;

    public static boolean isBleEnabled() {
        return Pref.getBooleanDefaultFalse(PREF_BLE_ENABLED);
    }

    public static boolean isSourceEnabled() {
        return Pref.getBooleanDefaultFalse(PREF_SOURCE_ENABLED);
    }

    public static boolean isEnabled() {
        return isBleEnabled() || isSourceEnabled();
    }

    public static String pairingCode() {
        return Pref.getString(PREF_PAIRING_CODE, "").trim().replace("-", "").replace(" ", "");
    }

    // "tandem_app": piggyback on the official app's authenticated link; "own": pair with a code.
    public static boolean useTandemAppPairing() {
        return !"own".equals(Pref.getString(PREF_CONNECTION_MODE, "tandem_app"));
    }

    public static boolean shareWithTconnectApp() {
        return Pref.getBoolean(PREF_SHARE_TCONNECT, true);
    }

    private static void startWith(final String function) {
        Inevitable.task("tandem-changed-" + function, 1000, () -> JoH.startService(TandemPumpService.class, "function", function));
    }

    public static void startWithRefresh() {
        startWith("refresh");
    }

    // Called from the settings screen whenever any Tandem preference changes.
    public static void settingsChanged() {
        TandemSourceClient.reset();
        if (isEnabled()) {
            showIobOnWidget();
            startWithRefresh();
        } else {
            startWith("stop");
        }
    }

    // IOB reaches the widget through the extra status line's pump section.
    private static void showIobOnWidget() {
        Pref.setBoolean("extra_status_line", true);
        Pref.setBoolean("widget_status_line", true);
        Pref.setBoolean("status_line_pump_reservoir", true);
    }

    public static void startIfEnabled() {
        if (isEnabled() && JoH.ratelimit("tandem-start", 40)) {
            startWithRefresh();
        }
    }

    public static void immortality() {
        if (started_at == -1) {
            startIfEnabled();
        }
    }
}
