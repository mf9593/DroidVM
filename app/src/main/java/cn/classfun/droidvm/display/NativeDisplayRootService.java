// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.display;

import static cn.classfun.droidvm.lib.utils.StringUtils.fmt;

import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.topjohnwu.superuser.ipc.RootService;

import java.lang.reflect.Method;

/**
 * Root-process broker for native display.
 *
 * <p>The in-process daemon runs as the app UID, so it cannot look up the
 * ICrosvmAndroidDisplayService binder crosvm (root) registers in servicemanager, and it cannot
 * broadcast a real broker binder without a system context. This libsu RootService does only the
 * one lookup that needs root and hands the crosvm binder back over binder to the UI. Input keeps
 * the existing daemon {@code vm_input} fallback, so this service deliberately does not own the
 * input sockets.</p>
 */
public final class NativeDisplayRootService extends RootService {
    private static final String TAG = "NativeDisplayRoot";

    private final INativeDisplayRootService.Stub binder = new INativeDisplayRootService.Stub() {
        @Override
        public IBinder waitForDisplayBinder(String serviceName) {
            return lookup(serviceName);
        }

        @Override
        public boolean writeInput(String vmId, String screenId, int channel, byte[] data) {
            // The UI's DirectInputSink falls back to vm_input on false. Keeping the root service
            // display-only means one binder owner and no duplicate evdev writers.
            return false;
        }

        @Override
        public int setKeyboardGrab(String vmId, String screenId, boolean grab, IBinder token) {
            // Physical-keyboard grab stays with the daemon; 0 means "not held", which the console
            // already handles by leaving its own key handling in place.
            return 0;
        }

        @Override
        public void setKeyEcho(String vmId, String screenId, IPhysicalKeyEcho echo) {
        }
    };

    @Override
    public IBinder onBind(@NonNull Intent intent) {
        return binder;
    }

    /**
     * Blocks until the service is registered (crosvm registers it during startup) or the timeout
     * expires. This runs on a binder thread in the root process, not on the UI.
     */
    @Nullable
    private static IBinder lookup(@Nullable String serviceName) {
        if (serviceName == null || serviceName.isEmpty()) return null;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method check = sm.getMethod("checkService", String.class);
            Method waitFor = sm.getMethod("waitForService", String.class);
            Object direct = check.invoke(null, serviceName);
            if (direct instanceof IBinder) {
                Log.i(TAG, fmt("display service found: %s", serviceName));
                return (IBinder) direct;
            }
            Log.i(TAG, fmt("display service not up yet, waiting: %s", serviceName));
            Object waited = waitFor.invoke(null, serviceName);
            if (waited instanceof IBinder) {
                Log.i(TAG, fmt("display service appeared: %s", serviceName));
                return (IBinder) waited;
            }
        } catch (Throwable t) {
            Log.w(TAG, fmt("display service lookup failed: %s", t));
        }
        return null;
    }
}
