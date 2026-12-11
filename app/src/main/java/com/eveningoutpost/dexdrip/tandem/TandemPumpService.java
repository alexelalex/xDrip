package com.eveningoutpost.dexdrip.tandem;

import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.models.UserError;
import com.eveningoutpost.dexdrip.utilitymodels.Constants;
import com.eveningoutpost.dexdrip.utilitymodels.PumpStatus;
import com.eveningoutpost.dexdrip.utilitymodels.StatusItem;
import com.eveningoutpost.dexdrip.utils.framework.ForegroundService;
import com.eveningoutpost.dexdrip.utils.framework.WakeLockTrampoline;
import com.eveningoutpost.dexdrip.xdrip;

import java.util.ArrayList;
import java.util.List;

import static com.eveningoutpost.dexdrip.utilitymodels.StatusItem.Highlight.BAD;
import static com.eveningoutpost.dexdrip.utilitymodels.StatusItem.Highlight.GOOD;
import static com.eveningoutpost.dexdrip.utilitymodels.StatusItem.Highlight.NORMAL;
import static com.eveningoutpost.dexdrip.utilitymodels.StatusItem.Highlight.NOTICE;

// Owns the pump Bluetooth link and the Tandem Source poll; wakes every few minutes as a watchdog.
public class TandemPumpService extends ForegroundService {

    private static final String TAG = "TandemPumpService";
    private static final long WAKEUP_MS = 5 * Constants.MINUTE_IN_MS;
    // Skip the cloud while the pump link has delivered IOB this recently.
    private static final long PUMP_FRESH_MS = 10 * Constants.MINUTE_IN_MS;

    private static volatile long nextWakeup = 0;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final PowerManager.WakeLock wl = JoH.getWakeLock("tandem-service", 60_000);
        try {
            final String function = intent != null ? intent.getStringExtra("function") : null;
            if ("stop".equals(function) || !TandemEntry.isEnabled()) {
                shutdown();
                return START_NOT_STICKY;
            }
            TandemEntry.started_at = TandemEntry.started_at == -1 ? JoH.tsl() : TandemEntry.started_at;

            final TandemConnection pump = TandemEntry.isBleEnabled() ? TandemConnection.get(this) : TandemConnection.getIfExists();
            if (TandemEntry.isBleEnabled()) {
                pump.start();
            } else if (pump != null) {
                pump.stop();
            }

            if (TandemEntry.isSourceEnabled() && JoH.ratelimit("tandem-source-poll", 60)) {
                final boolean pumpFresh = pump != null && pump.isConnected() && JoH.msSince(pump.lastIobTime) < PUMP_FRESH_MS;
                if (!pumpFresh || "refresh".equals(function)) {
                    new Thread(() -> {
                        final TandemSourceClient.IobSnapshot snap = TandemSourceClient.get().poll();
                        if (snap != null) TandemIob.fromCloud(snap.iob, snap.timestamp);
                    }, "tandem-source").start();
                }
            }
            scheduleWakeup();
        } finally {
            JoH.releaseWakeLock(wl);
        }
        return START_STICKY;
    }

    private void scheduleWakeup() {
        nextWakeup = JoH.tsl() + WAKEUP_MS;
        JoH.wakeUpIntent(xdrip.getAppContext(), WAKEUP_MS, WakeLockTrampoline.getPendingIntent(TandemPumpService.class, Constants.TANDEM_SERVICE_FAILOVER_ID));
    }

    private void shutdown() {
        final TandemConnection pump = TandemConnection.getIfExists();
        if (pump != null) pump.stop();
        JoH.cancelAlarm(xdrip.getAppContext(), WakeLockTrampoline.getPendingIntent(TandemPumpService.class, Constants.TANDEM_SERVICE_FAILOVER_ID));
        TandemEntry.started_at = -1;
        nextWakeup = 0;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        TandemEntry.started_at = -1;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static List<StatusItem> megaStatus() {
        final List<StatusItem> l = new ArrayList<>();
        final double iob = PumpStatus.getBolusIoB();
        l.add(new StatusItem("Insulin on board", iob >= 0 ? JoH.qs(iob, 2) + "U" : "none / expired", iob >= 0 ? GOOD : NOTICE));
        if (iob >= 0) {
            l.add(new StatusItem("IOB age", JoH.niceTimeScalar(JoH.msSince(PumpStatus.getBolusIoBTime())) + " (" + TandemIob.lastSource() + ")"));
        }
        if (TandemEntry.isBleEnabled()) {
            final TandemConnection pump = TandemConnection.getIfExists();
            l.add(new StatusItem());
            l.add(new StatusItem("Pump Bluetooth", pump == null ? "Not started" : pump.state, pump != null && pump.isConnected() ? GOOD : NORMAL));
            if (pump != null) {
                if (pump.model != null) l.add(new StatusItem("Model", pump.model));
                if (pump.isConnected()) l.add(new StatusItem("Connected for", JoH.niceTimeScalar(JoH.msSince(pump.connectedSince))));
                if (pump.lastIobTime > 0) l.add(new StatusItem("Last pump IOB", JoH.qs(pump.lastIob, 2) + "U, " + JoH.niceTimeScalar(JoH.msSince(pump.lastIobTime)) + " ago"));
                if (pump.lastError != null) l.add(new StatusItem("Last error", pump.lastError, BAD));
            }
            if (TandemEntry.useTandemAppPairing()) {
                l.add(new StatusItem("Connection mode", "Using the Tandem app's pairing"));
            } else {
                l.add(new StatusItem("Connection mode", "Own pairing"));
                l.add(new StatusItem("Pairing code", TandemEntry.pairingCode().isEmpty() ? "not entered" : "entered"));
                l.add(new StatusItem("Share with Tandem app", TandemEntry.shareWithTconnectApp() ? "Yes" : "No"));
            }
        }
        if (TandemEntry.isSourceEnabled()) {
            l.add(new StatusItem());
            l.add(new StatusItem("Tandem Source", TandemSourceClient.lastStatus, TandemSourceClient.lastStatus.startsWith("OK") ? GOOD : BAD));
            if (TandemSourceClient.lastPoll > 0) l.add(new StatusItem("Last cloud poll", JoH.niceTimeScalar(JoH.msSince(TandemSourceClient.lastPoll)) + " ago"));
            final TandemSourceClient.IobSnapshot snap = TandemSourceClient.lastSnapshot;
            if (snap != null) l.add(new StatusItem("Cloud IOB", JoH.qs(snap.iob, 2) + "U at " + JoH.dateTimeText(snap.timestamp)));
            if (TandemSourceClient.lastUpload != null) l.add(new StatusItem("Last pump upload", TandemSourceClient.lastUpload));
        }
        if (nextWakeup > 0) {
            l.add(new StatusItem());
            l.add(new StatusItem("Next check", JoH.niceTimeScalar(nextWakeup - JoH.tsl())));
        }
        return l;
    }
}
