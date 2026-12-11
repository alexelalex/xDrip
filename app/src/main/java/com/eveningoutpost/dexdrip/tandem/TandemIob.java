package com.eveningoutpost.dexdrip.tandem;

import com.eveningoutpost.dexdrip.WidgetUpdateService;
import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.models.UserError;
import com.eveningoutpost.dexdrip.utilitymodels.PersistentStore;
import com.eveningoutpost.dexdrip.utilitymodels.PumpStatus;

// Writes pump values into xDrip's PumpStatus, which feeds the widget, status line, watches and followers.
public class TandemIob {

    private static final String TAG = "TandemIob";
    private static final String LAST_SOURCE = "tandem-iob-source";

    public static final String SOURCE_PUMP = "pump (Bluetooth)";
    public static final String SOURCE_CLOUD = "Tandem Source";

    public static synchronized void fromPump(double iobUnits) {
        PumpStatus.setBolusIoB(iobUnits);
        PersistentStore.setString(LAST_SOURCE, SOURCE_PUMP);
        UserError.Log.d(TAG, "IOB from pump: " + iobUnits);
        publish();
    }

    // Cloud data is a snapshot from the last bolus/BG event, so it never overrides a newer pump reading.
    public static synchronized boolean fromCloud(double iobUnits, long eventTime) {
        if (eventTime <= PumpStatus.getBolusIoBTime() || eventTime > JoH.tsl() + 60_000) {
            return false;
        }
        PumpStatus.setBolusIoB(iobUnits, eventTime);
        PersistentStore.setString(LAST_SOURCE, SOURCE_CLOUD);
        UserError.Log.d(TAG, "IOB from Tandem Source: " + iobUnits + " at " + JoH.dateTimeText(eventTime));
        publish();
        return true;
    }

    public static void battery(int percent) {
        PumpStatus.setBattery(percent);
        publish();
    }

    public static void reservoir(double units) {
        PumpStatus.setReservoir(units);
        publish();
    }

    public static String lastSource() {
        return PersistentStore.getString(LAST_SOURCE);
    }

    private static void publish() {
        PumpStatus.syncUpdate();
        WidgetUpdateService.staticRefreshWidgets();
    }
}
