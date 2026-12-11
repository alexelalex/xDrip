package com.eveningoutpost.dexdrip.tandem;

import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;

import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.models.UserError;
import com.jwoglom.pumpx2.pump.PumpState;
import com.jwoglom.pumpx2.pump.TandemError;
import com.jwoglom.pumpx2.pump.bluetooth.PumpReadyState;
import com.jwoglom.pumpx2.pump.bluetooth.TandemBluetoothHandler;
import com.jwoglom.pumpx2.pump.bluetooth.TandemConfig;
import com.jwoglom.pumpx2.pump.bluetooth.TandemPump;
import com.jwoglom.pumpx2.pump.messages.Message;
import com.jwoglom.pumpx2.pump.messages.builders.CurrentBatteryRequestBuilder;
import com.jwoglom.pumpx2.pump.messages.models.ApiVersion;
import com.jwoglom.pumpx2.pump.messages.models.InsulinUnit;
import com.jwoglom.pumpx2.pump.messages.models.KnownDeviceModel;
import com.jwoglom.pumpx2.pump.messages.models.PairingCodeType;
import com.jwoglom.pumpx2.pump.messages.request.currentStatus.ControlIQIOBRequest;
import com.jwoglom.pumpx2.pump.messages.request.currentStatus.InsulinStatusRequest;
import com.jwoglom.pumpx2.pump.messages.request.currentStatus.NonControlIQIOBRequest;
import com.jwoglom.pumpx2.pump.messages.response.authentication.AbstractCentralChallengeResponse;
import com.jwoglom.pumpx2.pump.messages.response.authentication.AbstractPumpChallengeResponse;
import com.jwoglom.pumpx2.pump.messages.response.currentStatus.ControlIQIOBResponse;
import com.jwoglom.pumpx2.pump.messages.response.currentStatus.CurrentBatteryAbstractResponse;
import com.jwoglom.pumpx2.pump.messages.response.currentStatus.InsulinStatusResponse;
import com.jwoglom.pumpx2.pump.messages.response.currentStatus.NonControlIQIOBResponse;
import com.jwoglom.pumpx2.pump.messages.response.qualifyingEvent.QualifyingEvent;
import com.welie.blessed.BluetoothPeripheral;
import com.welie.blessed.BondState;
import com.welie.blessed.HciStatus;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.security.Security;
import java.util.Set;

/**
 * Read-only t:slim X2 / Mobi link via pumpX2. Only status reads are sent; insulin-affecting
 * actions stay blocked because enableActionsAffectingInsulinDelivery() is never called.
 */
public class TandemConnection {

    private static final String TAG = "TandemConnection";
    private static final long POLL_MS = 60_000;
    private static final long EVENT_DEBOUNCE_MS = 1_000;
    private static final long MIN_REFRESH_GAP_MS = 5_000;
    private static final long REQUEST_SPACING_MS = 600;

    private enum IobMode { UNKNOWN, CONTROL_IQ, NON_CONTROL_IQ }

    // pumpX2's TandemBluetoothHandler is a process singleton bound to the first pump object.
    private static volatile TandemConnection instance;

    public static synchronized TandemConnection get(Context context) {
        if (instance == null) instance = new TandemConnection(context.getApplicationContext());
        return instance;
    }

    public static TandemConnection getIfExists() {
        return instance;
    }

    private final Context context;
    private final Handler handler;
    private Pump pump;
    private TandemBluetoothHandler btHandler;

    private volatile BluetoothPeripheral peripheral;
    private volatile AbstractCentralChallengeResponse challenge;
    private volatile boolean stopped = true;
    private volatile boolean connected = false;
    private volatile boolean waitingForCode = false;
    private volatile IobMode iobMode = IobMode.UNKNOWN;
    private volatile long lastRefresh = 0;
    private volatile boolean sharedAuthMode = false;
    private volatile boolean listening = false;
    private volatile boolean linkActive = false;
    // Shared mode: the Tandem app doesn't know our transaction ids, so only ask while it is quiet.
    private static final long SHARED_QUIET_MS = 30_000;
    private static final long SHARED_BACKOFF_MS = 30 * 60_000;
    private static final long SHARED_STATUS_EVERY_MS = 30 * 60_000;
    private volatile long lastOtherTraffic = 0;
    private volatile long lastOwnSend = 0;
    private volatile long lastSharedStatus = 0;
    private volatile long sharedBackoffUntil = 0;

    public volatile String state = "Stopped";
    public volatile String model = null;
    public volatile double lastIob = -1;
    public volatile long lastIobTime = 0;
    public volatile long connectedSince = 0;
    public volatile String lastError = null;

    private TandemConnection(Context context) {
        this.context = context;
        final HandlerThread thread = new HandlerThread("tandem-ble");
        thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    public synchronized void start() {
        stopped = false;
        if (pump == null) {
            // JPAKE pairing needs the full BouncyCastle provider, not Android's stripped one.
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
            Security.addProvider(new BouncyCastleProvider());
            timber.log.Timber.plant(new timber.log.Timber.DebugTree()); // pumpX2 logs via Timber
            sharedAuthMode = TandemEntry.useTandemAppPairing();
            final TandemConfig config = new TandemConfig()
                    .withPairingCodeType(TandemEntry.pairingCode().length() == 16 ? PairingCodeType.LONG_16CHAR : PairingCodeType.SHORT_6CHAR);
            if (!sharedAuthMode) {
                // Never unbond in shared mode: the bond belongs to the official Tandem app.
                config.withUnbondAfterInitialConnectionHardFailuresCount(2);
            }
            pump = new Pump(context, config);
            if (sharedAuthMode) {
                pump.enableTconnectAppConnectionSharing();
                pump.relyOnConnectionSharingForAuthentication();
                pump.enableSendSharedConnectionResponseMessages();
            } else if (TandemEntry.shareWithTconnectApp()) {
                pump.enableTconnectAppConnectionSharing();
            }
            btHandler = TandemBluetoothHandler.getInstance(context, pump, null);
        } else if (sharedAuthMode != TandemEntry.useTandemAppPairing()) {
            setState("Connection mode changed: force-stop and reopen xDrip to apply");
            return;
        }
        if (connected) {
            refresh("start");
            return;
        }
        if (waitingForCode) {
            tryPairWithSavedCode();
            return;
        }
        if (linkActive) {
            return; // a connection attempt or idle shared link is already in progress
        }
        setState("Scanning for pump");
        handler.post(() -> {
            try {
                btHandler.startScan();
            } catch (SecurityException e) {
                error("Bluetooth permission missing: " + e.getMessage());
            }
        });
    }

    public synchronized void stop() {
        stopped = true;
        handler.removeCallbacksAndMessages(null);
        try {
            if (btHandler != null) btHandler.stop();
        } catch (Throwable t) {
            UserError.Log.e(TAG, "stop: " + t);
        }
        connected = false;
        listening = false;
        linkActive = false;
        setState("Stopped");
    }

    // Clears pumpX2's saved pairing so the next start pairs from scratch.
    public void forgetPairing() {
        stop();
        PumpState.resetState(context);
        waitingForCode = false;
    }

    public boolean isConnected() {
        return connected || listening;
    }

    // Backstop for missed pump events; also used by the service's periodic wakeup.
    public void refresh(String reason) {
        if (sharedAuthMode) {
            sharedRefresh(reason);
            return;
        }
        if (stopped || !connected || peripheral == null) return;
        if (JoH.msSince(lastRefresh) < MIN_REFRESH_GAP_MS) return;
        lastRefresh = JoH.tsl();
        UserError.Log.d(TAG, "refresh: " + reason);
        long delay = 0;
        send(iobMode == IobMode.NON_CONTROL_IQ ? new NonControlIQIOBRequest() : new ControlIQIOBRequest(), delay);
        if (iobMode == IobMode.UNKNOWN) {
            // Pumps without Control-IQ don't answer the Control-IQ request; fall back once.
            handler.postDelayed(() -> {
                if (iobMode == IobMode.UNKNOWN && connected) {
                    send(new NonControlIQIOBRequest(), 0);
                }
            }, 4_000);
        }
        final ApiVersion apiVersion = PumpState.getPumpAPIVersion();
        if (apiVersion != null) {
            send(CurrentBatteryRequestBuilder.create(apiVersion), delay += REQUEST_SPACING_MS);
        }
        send(new InsulinStatusRequest(), delay + REQUEST_SPACING_MS);
    }

    private void sharedRefresh(String reason) {
        if (stopped || !listening || peripheral == null || JoH.tsl() < sharedBackoffUntil) return;
        final long quiet = JoH.msSince(lastOtherTraffic);
        if (quiet < SHARED_QUIET_MS) {
            handler.removeCallbacks(eventRunnable);
            handler.postDelayed(eventRunnable, SHARED_QUIET_MS - quiet + 500);
            return;
        }
        if (JoH.msSince(lastRefresh) < MIN_REFRESH_GAP_MS) return;
        lastRefresh = JoH.tsl();
        lastOwnSend = lastRefresh;
        UserError.Log.d(TAG, "shared refresh: " + reason);
        send(iobMode == IobMode.NON_CONTROL_IQ ? new NonControlIQIOBRequest() : new ControlIQIOBRequest(), 0);
        if (JoH.msSince(lastSharedStatus) > SHARED_STATUS_EVERY_MS) {
            lastSharedStatus = JoH.tsl();
            send(new InsulinStatusRequest(), REQUEST_SPACING_MS);
        }
    }

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (stopped || !isConnected()) return;
            refresh("poll");
            handler.postDelayed(this, POLL_MS);
        }
    };

    private final Runnable eventRunnable = () -> refresh("pump event");

    private void send(final Message message, final long delay) {
        handler.postDelayed(() -> {
            final BluetoothPeripheral p = peripheral;
            if (stopped || p == null || pump == null) return;
            try {
                pump.sendCommand(p, message);
            } catch (Throwable t) {
                UserError.Log.e(TAG, "send " + message.getClass().getSimpleName() + " failed: " + t);
            }
        }, delay);
    }

    private void tryPairWithSavedCode() {
        final String code = TandemEntry.pairingCode();
        final BluetoothPeripheral p = peripheral;
        if (p == null || pump == null) return;
        if (code.isEmpty()) {
            setState("Waiting for pairing code: enter the code shown on the pump in xDrip settings");
            return;
        }
        setState("Pairing");
        handler.post(() -> {
            try {
                PumpState.setPairingCode(context, code);
                pump.pair(p, challenge, code);
            } catch (Throwable t) {
                error("Pairing failed: " + t.getMessage());
            }
        });
    }

    private void setState(String s) {
        state = s;
        UserError.Log.d(TAG, s);
    }

    private void error(String s) {
        lastError = JoH.hourMinuteString() + " " + s;
        UserError.Log.e(TAG, s);
    }

    private class Pump extends TandemPump {

        Pump(Context ctx, TandemConfig config) {
            super(ctx, config);
        }

        @Override
        public boolean onPumpDiscovered(BluetoothPeripheral p, ScanResult scanResult, PumpReadyState readyState) {
            if (stopped) return false;
            setState("Found " + p.getName() + ", connecting");
            linkActive = true;
            return super.onPumpDiscovered(p, scanResult, readyState);
        }

        @Override
        public void onInitialPumpConnection(BluetoothPeripheral p) {
            peripheral = p;
            if (sharedAuthMode) {
                setState("Connected, waiting for the Tandem app to talk to the pump (open it if this persists)");
                super.onInitialPumpConnection(p);
                return;
            }
            // pumpX2 waits for a bond but doesn't start one; without this no system prompt appears.
            if (p.getBondState() != BondState.BONDED) {
                setState("Accept the Bluetooth pairing request on the phone");
                p.createBond();
            }
            super.onInitialPumpConnection(p);
        }

        @Override
        public void onWaitingForPairingCode(BluetoothPeripheral p, AbstractCentralChallengeResponse centralChallenge) {
            peripheral = p;
            challenge = centralChallenge;
            if (sharedAuthMode) {
                setState("Pump wants a new pairing; waiting for the Tandem app to reconnect instead");
                return;
            }
            waitingForCode = true;
            tryPairWithSavedCode();
        }

        @Override
        public void onInvalidPairingCode(BluetoothPeripheral p, AbstractPumpChallengeResponse resp) {
            error("Pump rejected the pairing code");
            PumpState.setPairingCode(context, null);
            setState("Pairing code rejected: open Pair Device on the pump and enter the new code in settings");
        }

        @Override
        public void onPumpModel(BluetoothPeripheral p, KnownDeviceModel m) {
            super.onPumpModel(p, m);
            model = m == KnownDeviceModel.MOBI ? "Tandem Mobi" : m == KnownDeviceModel.TSLIM_X2 ? "t:slim X2" : String.valueOf(m);
        }

        @Override
        public void onPumpConnected(BluetoothPeripheral p) {
            peripheral = p;
            if (sharedAuthMode) {
                return; // listen-only: skip pumpX2's startup requests
            }
            connected = true;
            waitingForCode = false;
            connectedSince = JoH.tsl();
            super.onPumpConnected(p);
            setState(sharedAuthMode ? "Connected via the Tandem app's pairing" : "Connected");
            // Give the API version reply (needed for the battery request) time to arrive.
            handler.postDelayed(() -> refresh("connected"), 2_500);
            handler.removeCallbacks(pollRunnable);
            handler.postDelayed(pollRunnable, POLL_MS);
        }


        @Override
        public void onReceiveMessage(BluetoothPeripheral p, Message message) {
            if (sharedAuthMode) {
                if (JoH.msSince(lastOwnSend) > 3_000) lastOtherTraffic = JoH.tsl();
                if (!listening) {
                    listening = true;
                    connectedSince = JoH.tsl();
                    setState("Connected through the Tandem app's link");
                    handler.removeCallbacks(pollRunnable);
                    handler.postDelayed(pollRunnable, POLL_MS);
                }
            }
            if (message instanceof ControlIQIOBResponse) {
                iobMode = IobMode.CONTROL_IQ;
                onIob(InsulinUnit.from1000To1(((ControlIQIOBResponse) message).getPumpDisplayedIOB()));
            } else if (message instanceof NonControlIQIOBResponse) {
                if (iobMode == IobMode.UNKNOWN) iobMode = IobMode.NON_CONTROL_IQ;
                if (iobMode == IobMode.NON_CONTROL_IQ) {
                    onIob(InsulinUnit.from1000To1(((NonControlIQIOBResponse) message).getIOB()));
                }
            } else if (message instanceof CurrentBatteryAbstractResponse) {
                TandemIob.battery(((CurrentBatteryAbstractResponse) message).getBatteryPercent());
            } else if (message instanceof InsulinStatusResponse) {
                TandemIob.reservoir(((InsulinStatusResponse) message).getCurrentInsulinAmount());
            }
        }

        private void onIob(double units) {
            lastIob = units;
            lastIobTime = JoH.tsl();
            TandemIob.fromPump(units);
        }

        @Override
        public void onReceiveQualifyingEvent(BluetoothPeripheral p, Set<QualifyingEvent> events) {
            handler.removeCallbacks(eventRunnable);
            handler.postDelayed(eventRunnable, EVENT_DEBOUNCE_MS);
        }

        @Override
        public boolean onPumpDisconnected(BluetoothPeripheral p, HciStatus status) {
            if (sharedAuthMode && listening && JoH.msSince(lastOwnSend) < 10_000) {
                sharedBackoffUntil = JoH.tsl() + SHARED_BACKOFF_MS;
                error("Pump dropped the link right after xDrip asked; listening only for 30 min");
            }
            listening = false;
            linkActive = false;
            connected = false;
            handler.removeCallbacks(pollRunnable);
            setState(stopped ? "Stopped" : "Disconnected (" + status + "), reconnecting");
            super.onPumpDisconnected(p, status);
            return !stopped;
        }

        @Override
        public void onPumpCriticalError(BluetoothPeripheral p, TandemError reason) {
            super.onPumpCriticalError(p, reason);
            if (reason == TandemError.SHARING_CONNECTION_WITH_TCONNECT_APP) {
                error("The t:slim mobile app is connected; enable 'Share connection with Tandem app' or close that app");
            } else {
                error("Pump error: " + reason);
            }
        }
    }
}
