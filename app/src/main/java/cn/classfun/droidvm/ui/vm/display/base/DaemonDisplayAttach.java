// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.ui.vm.display.base;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.topjohnwu.superuser.ipc.RootService;

import java.util.UUID;

import cn.classfun.droidvm.display.INativeDisplayRootService;
import cn.classfun.droidvm.display.NativeDisplayRootService;
import cn.classfun.droidvm.lib.store.vm.NativeDisplay;

/**
 * Acquires the daemon's broker binder ({@link INativeDisplayRootService}) for a display activity.
 * The binder can't ride the JSON-RPC channel, so the flow is: send {@code display_attach} with a
 * per-attach random nonce, and the daemon (uid=0) broadcasts the binder back; only the broadcast
 * carrying our nonce is accepted, so another app spoofing the exported action can't slip us a
 * fake broker. Retries while the daemon connection is still coming up. Shared by the native and
 * VNC display activities, which use the binder for the direct evdev input sink (and the native
 * path additionally for the per-VM display binder lookup).
 */
public final class DaemonDisplayAttach {
    private static final String TAG = "DaemonDisplayAttach";
    private static final int MAX_ATTEMPTS = 10;
    private static final long RETRY_DELAY_MS = 500;

    public interface Listener {
        /** The broker binder arrived (fired once, on the main thread). */
        void onAttached(@NonNull INativeDisplayRootService service);

        /** The daemon died after attach; direct paths must fall back (main thread). */
        void onLost();
    }

    private final Activity activity;
    private final Handler mainHandler;
    private final Listener listener;
    private final String nonce = UUID.randomUUID().toString();
    @Nullable
    private INativeDisplayRootService service;
    private boolean receiverRegistered;
    private boolean attached;
    /** libsu root-process broker; the in-process daemon cannot look up crosvm's service. */
    @Nullable
    private ServiceConnection rootConnection;
    private boolean rootBound;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            var bundle = intent.getBundleExtra(NativeDisplay.EXTRA_BUNDLE);
            if (bundle == null || !nonce.equals(bundle.getString(NativeDisplay.EXTRA_NONCE))) {
                return;
            }
            var binder = bundle.getBinder(NativeDisplay.EXTRA_BINDER);
            if (binder != null) {
                onBinderReceived(binder);
            }
        }
    };

    private final IBinder.DeathRecipient deathRecipient;

    public DaemonDisplayAttach(@NonNull Activity activity, @NonNull Handler mainHandler,
                               @NonNull Listener listener) {
        this.activity = activity;
        this.mainHandler = mainHandler;
        this.listener = listener;
        this.deathRecipient = () -> mainHandler.post(() -> {
            Log.w(TAG, "daemon broker binder died");
            service = null;
            listener.onLost();
        });
    }

    /** Registers the nonce-matched broadcast receiver and requests the broker binder. */
    public void start() {
        activity.registerReceiver(receiver,
            new IntentFilter(NativeDisplay.BINDER_BROADCAST_ACTION), Context.RECEIVER_EXPORTED);
        receiverRegistered = true;
        bindRootService();
        request(MAX_ATTEMPTS);
    }

    /**
     * Bind the root-process broker. The daemon runs in-process as the app UID on Android 17 and
     * can neither lookup crosvm's servicemanager entry nor broadcast a real broker binder, so
     * this is the path native display actually needs; the daemon broadcast remains as fallback
     * for builds where the standalone root daemon works.
     */
    private void bindRootService() {
        if (rootBound) return;
        rootConnection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                mainHandler.post(() -> onBinderReceived(binder));
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                mainHandler.post(listener::onLost);
            }
        };
        try {
            RootService.bind(new Intent(activity, NativeDisplayRootService.class), rootConnection);
            rootBound = true;
            Log.i(TAG, "binding native-display root service");
        } catch (Throwable t) {
            rootBound = false;
            rootConnection = null;
            Log.w(TAG, "native-display root service bind failed", t);
        }
    }

    /** The broker binder, or null before attach / after the daemon died. */
    @Nullable
    public INativeDisplayRootService getService() {
        return service;
    }

    public void stop() {
        if (receiverRegistered) {
            try {
                activity.unregisterReceiver(receiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        if (rootBound) {
            try {
                RootService.unbind(rootConnection);
            } catch (Throwable t) {
                Log.w(TAG, "native-display root service unbind failed", t);
            }
            rootBound = false;
            rootConnection = null;
        }
        if (service != null) {
            try {
                service.asBinder().unlinkToDeath(deathRecipient, 0);
            } catch (Exception ignored) {
            }
        }
        service = null;
    }

    private void request(int attemptsLeft) {
        if (attached || activity.isFinishing()) {
            return;
        }
        cn.classfun.droidvm.lib.daemon.DaemonConnection.getInstance().buildRequest("display_attach")
            .put("nonce", nonce)
            .onError(e -> retry(attemptsLeft))
            .onUnsuccessful(r -> retry(attemptsLeft))
            .invoke();
    }

    private void retry(int attemptsLeft) {
        if (attemptsLeft <= 0) {
            Log.w(TAG, "display_attach exhausted retries; daemon broker unavailable");
            return;
        }
        mainHandler.postDelayed(() -> request(attemptsLeft - 1), RETRY_DELAY_MS);
    }

    private void onBinderReceived(@NonNull IBinder binder) {
        if (attached) {
            return; // ignore duplicate broadcasts
        }
        attached = true;
        var svc = INativeDisplayRootService.Stub.asInterface(binder);
        service = svc;
        try {
            binder.linkToDeath(deathRecipient, 0);
        } catch (RemoteException e) {
            Log.w(TAG, "linkToDeath failed", e);
        }
        listener.onAttached(svc);
    }
}
