// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.daemon.vm;

import java.util.Locale;

import static java.util.Objects.requireNonNull;
import static cn.classfun.droidvm.lib.store.enums.Enums.optEnum;
import static cn.classfun.droidvm.lib.utils.NetUtils.generateRandomAvailablePort;
import static cn.classfun.droidvm.lib.utils.ProcessUtils.shellKillProcess;
import static cn.classfun.droidvm.lib.utils.ProcessUtils.shellReadProcessState;
import static cn.classfun.droidvm.lib.utils.StringUtils.fmt;
import static cn.classfun.droidvm.lib.utils.StringUtils.generateRandomPassword;
import static cn.classfun.droidvm.lib.utils.StringUtils.urlEncodeBytesAll;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import cn.classfun.droidvm.daemon.Daemon;
import cn.classfun.droidvm.daemon.console.ConsoleStream;
import cn.classfun.droidvm.daemon.vm.backend.BackendBase;
import cn.classfun.droidvm.lib.utils.RunUtils;
import cn.classfun.droidvm.lib.data.CrosvmExit;
import cn.classfun.droidvm.lib.hugepage.PoolPreflight;
import cn.classfun.droidvm.lib.natives.NativeProcess;
import cn.classfun.droidvm.lib.natives.UnixHelper;
import cn.classfun.droidvm.lib.store.base.DataItem;
import cn.classfun.droidvm.lib.store.network.NetworkState;
import cn.classfun.droidvm.lib.store.vm.DisplayExporter;
import cn.classfun.droidvm.lib.store.vm.VMScreenConfig;
import cn.classfun.droidvm.lib.store.vm.VMBackend;
import cn.classfun.droidvm.lib.store.vm.VMConfig;
import cn.classfun.droidvm.lib.store.vm.VMNicConfig;
import cn.classfun.droidvm.lib.store.vm.VMState;
import cn.classfun.droidvm.lib.utils.JsonUtils;

public final class VMInstance extends VMConfig {
    private static final String TAG = "VMInstance";
    /**
     * Read from every thread that asks what this VM is doing -- IPC handlers, the auto-start
     * sweep, stopAll, the worker itself -- and written by the worker and by start(). Volatile so
     * that a reader outside {@link #startLock} sees the current answer rather than a cached one.
     */
    private volatile VMState state = VMState.STOPPED;
    /** Serialises the run-up to STARTING against a second caller; see {@link #start}. */
    private final Object startLock = new Object();
    private NativeProcess process;
    private boolean stoppedByUser = false;
    private int exitCode = -1;
    private BackendBase backend;
    private VMBackendInstance backendInstance;
    private Thread workerThread;
    private final VMInstanceStore store;
    private BootPlan bootPlan;
    private String bootEntryOverride;
    private volatile boolean rebootRequested = false;
    /** Set while a start that failed on unpinnable memory is being tried a second time. */
    private volatile boolean pinRetryUsed = false;
    /** One warning per start when the resource manager reports the leftover-VM EBUSY. */
    private volatile boolean gunyahBusyReported = false;
    /** The SHIM hand-off means the guest actually started; a stale warning can be cleared. */
    private volatile boolean gunyahReadyReported = false;
    /** A stop already has a watchdog; a second one would only duplicate the warning. */
    private volatile boolean stopWatchdogActive = false;
    /** A run this long counts as "the VM started", re-arming the one-shot pin retry. */
    private static final long PIN_RETRY_RESET_MS = 60_000;

    // Delay before relaunching on reboot: lets the kernel settle same-name TAP
    // teardown/recreate and throttles a guest reboot-loop (no restart cap).
    private static final long REBOOT_RELAUNCH_DELAY_MS = 500;

    public interface VMEventCallback {
        @SuppressWarnings("unused")
        void onVMEvent(@NonNull String vmId, @NonNull String event, @NonNull JSONObject data);
    }

    public VMInstance(@NonNull VMInstanceStore store) {
        super();
        this.store = store;
    }

    public VMInstance(@NonNull VMInstanceStore store, @NonNull JSONObject obj) throws JSONException {
        super(obj);
        this.store = store;
        if (obj.has("state")) state = VMState.valueOf(obj.getString("state"));
    }

    @NonNull
    public BackendBase getBackend() {
        if (this.backend == null) {
            VMBackend backend = optEnum(this.item, "backend", VMBackend.DEFAULT);
            this.backend = BackendBase.find(backend.name().toLowerCase(Locale.ROOT));
            if (this.backend == null) throw new RuntimeException(fmt(
                "Backend %s not found for VM %s",
                backend.name(), getName()
            ));
        }
        return this.backend;
    }

    @NonNull
    synchronized VMBackendInstance getBackendInstance() {
        if (this.backendInstance == null)
            this.backendInstance = getBackend().create(store.context, this);
        return this.backendInstance;
    }

    /**
     * Control socket of the running backend, or null when there is none. Reads the field rather
     * than {@link #getBackendInstance()} on purpose: asking for the path must never be what
     * creates a backend for a VM that is not running.
     */
    @Nullable
    public synchronized String getControlSocketPath() {
        return backendInstance == null ? null : backendInstance.getControlSocketPath();
    }

    /**
     * Forwards UI-sent evdev bytes to the running backend's native-display input channel for
     * [screenId] -- the screen the console that sent them is showing, which is what picks between
     * two screens' absolute devices.
     */
    public boolean writeNativeInput(@NonNull String screenId, int channel, @NonNull byte[] data) {
        // Only a running VM has a backend with bound input sockets; skip otherwise so a stale or
        // spoofed input call can't lazily create an idle backend instance.
        if (state != VMState.RUNNING) return false;
        return getBackendInstance().writeNativeInput(screenId, channel, data);
    }

    @NonNull
    public VMState getState() {
        return state;
    }

    public long getPid() {
        if (process != null) return process.pid();
        return -1;
    }

    private void setState(@NonNull VMState newState) {
        this.state = newState;
        Log.i(TAG, fmt("VM %s [%s] -> %s", getName(), getId().toString(), newState.name()));
        fireEvent("state", null);
        // The one place every transition passes through, so the foreground service a peripheral
        // may need is raised and dropped from the same edge the guest device appears on.
        PeripheralForegroundControl.refresh(store);
        // Same edge for the host USB devices this VM borrowed. Fully guarded: a state change is
        // never allowed to fail because of what the manager did with them.
        try {
            store.context.getUsb().onVmState(this, newState);
        } catch (Exception e) {
            Log.w(TAG, "usb: state hook failed", e);
        }
        // And the physical keyboard, if a console for this VM had it grabbed: a guest that is no
        // longer running has no keyboard socket to type into, so the keys go back to Android on
        // the same edge. Guarded for the same reason.
        try {
            store.context.getKeyboard().onVmState(this, newState);
        } catch (Exception e) {
            Log.w(TAG, "keyboard: state hook failed", e);
        }
    }

    private void fireEvent(@NonNull String event, @Nullable JSONObject extra) {
        var cb = store.context.vmEventCallback;
        if (cb == null) return;
        try {
            var data = new JSONObject();
            data.put("vm_id", getId().toString());
            data.put("vm_name", getName());
            data.put("state", state.name().toLowerCase(Locale.ROOT));
            data.put("event", event);
            if (event.equals("exited")) {
                data.put("exit_code", exitCode);
                var sio = getStream("stdio");
                if (sio != null) data.put("stdio", sio.getBuffer());
            }
            if (extra != null) JsonUtils.mergeJSONObject(data, extra);
            cb.onVMEvent(getId().toString(), event, data);
        } catch (JSONException e) {
            Log.w(TAG, "Failed to build event data", e);
        }
    }

    public boolean runControlCommand(@NonNull String command) {
        return getBackendInstance().runControlCommand(command) == 0;
    }

    /** Boot plan prepared for the current start; null when not started. */
    @Nullable
    public BootPlan getBootPlan() {
        return bootPlan;
    }

    /**
     * One-shot boot entry selection (id or title) from the GUI boot menu;
     * applies to the next {@link #start()} only and does not touch the
     * pinned entry in the config.
     */
    public void setBootEntryOverride(@Nullable String entryId) {
        bootEntryOverride = entryId;
    }

    /**
     * Takes this VM from STOPPED to STARTING and hands it to a worker thread.
     *
     * <p>Held under {@link #startLock} from the state test to the worker being handed the VM,
     * because two callers reaching here at once is no longer hypothetical: the auto-start sweep
     * runs behind the daemon's socket now, so a client's {@code vm_start} can arrive while the
     * sweep is looking at the same VM. Unlocked, both read STOPPED, both pass the test, and the
     * VM gets two worker threads and two crosvm processes against one set of taps and sockets.
     * The test alone cannot be made atomic -- it is the whole run-up to {@code setState} that has
     * to be, since that is what publishes the claim.</p>
     */
    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    public boolean start() {
        synchronized (startLock) {
            // REBOOTING is accepted too: the reboot relaunch calls start() from that
            // transient state (process already gone) and goes straight to STARTING.
            if (state != VMState.STOPPED && state != VMState.REBOOTING) {
                Log.w(TAG, fmt("VM %s is not stopped (state=%s), cannot start",
                    getId(), state.name()));
                try {
                    Daemon.debugLog("VM " + getName() + " start denied: state=" + state);
                } catch (Exception ignored) {
                }
                return false;
            }
            joinThreads(1000);
            if (!setupTaps()) {
                try {
                    Daemon.debugLog("VM " + getName() + " start denied: setupTaps failed");
                } catch (Exception ignored) {
                }
                return false;
            }
            resolveVncConfig();
            stoppedByUser = false;
            exitCode = -1;
            setState(VMState.STARTING);
            var vmIdStr = getId().toString();
            workerThread = new Thread(this::runVM, fmt("VM-%s", vmIdStr));
            workerThread.setDaemon(true);
            workerThread.start();
            try {
                Daemon.debugLog("VM " + getName() + " worker VM-" + vmIdStr + " launched, state=STARTING");
            } catch (Exception ignored) {
            }
            Log.i(TAG, fmt(
                "Start requested for VM: %s [%s] via %s",
                getName(), vmIdStr, getBackend().name()
            ));
            return true;
        }
    }

    private void setupTap(int index, List<DataItem> createdNics, @NonNull DataItem netCfg, String vmId) throws Exception {
        var nic = new VMNicConfig(netCfg);
        var netId = nic.getNetworkId();
        if (netId == null) return;
        var netInst = store.networkStore.findById(UUID.fromString(netId));
        if (netInst == null) throw new RuntimeException(fmt("Network %s not found", netId));
        var netState = netInst.getState();
        if (netState != NetworkState.RUNNING) {
            Log.i(TAG, fmt("Network %s is %s, attempting to start it", netId, netState));
            if (!netInst.start())
                throw new RuntimeException(fmt("Failed to start network %s", netId));
            netState = netInst.getState();
            if (netState != NetworkState.RUNNING)
                throw new RuntimeException(fmt("Network %s still not running after start (state=%s)", netId, netState));
            Log.i(TAG, fmt("Network %s started successfully", netId));
        }
        var tapName = nic.getTapName();
        if (tapName == null) {
            tapName = fmt("vm%s-%d", vmId.substring(0, 8), index);
            nic.setTapName(tapName);
        }
        netInst.attachNic(nic, tapName);
        createdNics.add(netCfg);
        Log.i(TAG, fmt(
            "NIC %s attached to network %s for VM %s", tapName, netInst.getName(), vmId
        ));
    }

    private boolean setupTaps() {
        var nets = item.opt("networks", DataItem.newArray());
        if (nets.isEmpty()) return true;
        // The daemon always runs in-process on Android 17, but that says nothing about
        // privilege: in root mode the netbox helper still runs through libsu, and it is the
        // only thing that can create the TAP the guest's NIC needs. Skipping TAP setup just
        // because the daemon shares the app's process is what left every VM without --net.
        // The crosvm prebuilt has no SLIRP backend (its --net accepts tap-name/tap-fd only),
        // so no-root mode has no fallback either -- say so instead of pretending.
        if (RunUtils.isNoRootMode()) {
            Log.w(TAG, fmt("No-root mode: skipping TAP setup for VM %s (this crosvm has no SLIRP)", getId()));
            return true;
        }
        if (store.networkStore == null) {
            Log.e(TAG, fmt("VM %s has networks but no network store", getId()));
            return false;
        }
        var vmId = getId().toString();
        var createdNics = new ArrayList<DataItem>();
        try {
            var arr = nets.asArray();
            for (int i = 0; i < arr.size(); i++) {
                setupTap(i, createdNics, arr.get(i), vmId);
            }
        } catch (Exception e) {
            Log.e(TAG, fmt("Error setting up TAP for VM %s: %s", vmId, e.getMessage()), e);
            cleanupCreatedNics(createdNics);
            return false;
        }
        return true;
    }

    private void cleanupCreatedNics(@NonNull List<DataItem> nics) {
        for (var netCfg : nics)
            detachNic(new VMNicConfig(netCfg));
    }

    private void detachNic(@NonNull VMNicConfig nic) {
        var tapName = nic.getTapName();
        if (tapName == null) return;
        var netId = nic.getNetworkId();
        var netInst = netId != null
            ? store.networkStore.findById(UUID.fromString(netId)) : null;
        if (netInst != null) {
            netInst.detachNic(nic, tapName);
        } else {
            // network gone; remove the tap directly
            var net = store.networkStore.backend;
            net.removeInterface(tapName);
            net.deleteTap(tapName);
        }
    }

    /**
     * Fills in whatever each VNC-bound screen left unset before the VM starts.
     *
     * <p>Per screen, not per VM: two screens exporting over VNC are two servers, and crosvm
     * refuses to start when they land on the same port -- so an unset port is resolved once for
     * each of them, and the one just handed out is held against the next lookup because it is not
     * bound yet and would otherwise still look free.</p>
     */
    private void resolveVncConfig() {
        var taken = new ArrayList<Long>();
        for (var screen : VMScreenConfig.listOf(item)) {
            if (!screen.isEnabled() || screen.getExporter() != DisplayExporter.VNC) continue;
            var port = screen.getVncPort();
            if (port <= 0 || taken.contains(port)) {
                int fresh = generateRandomAvailablePort();
                while (fresh > 0 && taken.contains((long) fresh))
                    fresh = generateRandomAvailablePort();
                if (fresh > 0) {
                    screen.setVncPort(fresh);
                    port = fresh;
                    Log.i(TAG, fmt("VM %s: auto-assigned VNC port %d for screen %s",
                        getName(), fresh, screen.id));
                } else {
                    Log.e(TAG, fmt("VM %s: failed to find available VNC port for screen %s",
                        getName(), screen.id));
                }
            }
            if (port > 0) taken.add(port);
            if (screen.isVncPasswordAuth() && screen.getVncPassword().isEmpty()) {
                screen.setVncPassword(generateRandomPassword(8));
                Log.i(TAG, fmt("VM %s: auto-generated VNC password for screen %s",
                    getName(), screen.id));
            }
        }
    }

    public boolean stop() {
        if (state != VMState.RUNNING && state != VMState.STARTING && state != VMState.SUSPENDED) {
            Log.w(TAG, fmt("Cannot stop VM %s: state=%s", getId(), state.name()));
            return false;
        }
        stoppedByUser = true;
        setState(VMState.STOPPING);
        if (getBackendInstance().hasControlSocket()) {
            Log.i(TAG, fmt("Stopping VM %s via control socket", getName()));
            if (runControlCommand("stop")) {
                watchStop(process);
                return true;
            }
            Log.w(TAG, fmt("Control stop failed for VM %s, falling back to SIGTERM", getName()));
        }
        if (process != null && process.isAlive()) {
            // One SIGTERM, never SIGKILL: killing a crosvm while its pages are still owned by
            // Gunyah is what leaves the resource manager holding the VM until the next boot.
            Log.i(TAG, fmt("Sending SIGTERM to VM %s once", getName()));
            process.destroy();
            watchStop(process);
        }
        return true;
    }

    /**
     * Watches one graceful stop without escalating to SIGKILL.
     *
     * <p>A crosvm that is still alive ten seconds after the stop request is either slow or
     * stuck. If it is in {@code D} (uninterruptible, usually inside a Gunyah/memory call),
     * killing it cannot work either: the slot is held by the resource manager and only a full
     * reboot clears it. Report that state so the home card can say so, instead of sending
     * signal after signal that only makes the residual worse.</p>
     */
    private void watchStop(@Nullable NativeProcess stopped) {
        if (stopped == null || stopWatchdogActive) return;
        stopWatchdogActive = true;
        new Thread(() -> {
            try {
                for (int i = 0; i < 100; i++) {
                    if (!stopped.isAlive()) return;
                    Thread.sleep(100);
                }
                if (!stopped.isAlive()) return;
                var procState = shellReadProcessState(stopped.pid());
                if ("D".equals(procState)) {
                    Log.w(TAG, fmt("VM %s crosvm is stuck in D state after stop; "
                        + "a full reboot is required", getName()));
                    try {
                        var extra = new JSONObject();
                        extra.put("detail", "crosvm stuck in D state");
                        fireEvent("gunyah_stuck", extra);
                    } catch (JSONException ignored) {
                    }
                } else {
                    Log.w(TAG, fmt("VM %s crosvm still alive after stop (state=%s); "
                        + "not force-killing", getName(), procState));
                }
            } catch (InterruptedException ignored) {
            } finally {
                stopWatchdogActive = false;
            }
        }, fmt("VM-stop-watch-%s", getId())).start();
    }

    public boolean reboot() {
        if (state != VMState.RUNNING) {
            Log.w(TAG, fmt("Cannot reboot VM %s: state=%s", getId(), state.name()));
            return false;
        }
        Log.i(TAG, fmt("Reboot requested for VM %s", getName()));
        // crosvm has no reset control command, so reboot = ask crosvm to exit and
        // let runVM() relaunch via the rebootRequested flag (kept set on fallback).
        rebootRequested = true;
        if (getBackendInstance().hasControlSocket()) {
            if (runControlCommand("stop")) return true;
            Log.w(TAG, fmt("Control stop failed for reboot of VM %s, falling back to destroy", getName()));
        }
        if (process != null && process.isAlive()) {
            process.destroy();
            shellKillProcess(process.pid());
        }
        return true;
    }

    public boolean suspend() {
        if (state != VMState.RUNNING) {
            Log.w(TAG, fmt("Cannot suspend VM %s: state=%s", getId(), state.name()));
            return false;
        }
        if (runControlCommand("suspend")) {
            setState(VMState.SUSPENDED);
            return true;
        }
        return false;
    }

    public boolean resume() {
        if (state != VMState.SUSPENDED) {
            Log.w(TAG, fmt("Cannot resume VM %s: state=%s", getId(), state.name()));
            return false;
        }
        if (runControlCommand("resume")) {
            setState(VMState.RUNNING);
            return true;
        }
        return false;
    }

    @NonNull
    public List<String> getStreamNames() {
        return new ArrayList<>(getBackendInstance().streams.keySet());
    }

    @NonNull
    public List<ConsoleStream> getStreams() {
        return new ArrayList<>(getBackendInstance().streams.values());
    }

    @Nullable
    public ConsoleStream getStream(@NonNull String streamName) {
        return getBackendInstance().streams.get(streamName);
    }

    public void joinThreads(long timeoutMs) {
        if (workerThread != null && workerThread.isAlive()) {
            try {
                workerThread.join(timeoutMs);
            } catch (InterruptedException ignored) {
            }
        }
        for (var stream : getBackendInstance().streams.values()) {
            var reader = stream.getReaderThread();
            if (reader != null && reader.isAlive()) {
                try {
                    reader.join(timeoutMs);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    public void clearLogs() {
        for (var stream : getStreams())
            stream.clear();
    }

    private void runVM() {
        var inst = getBackendInstance();
        var vmId = getId().toString();
        gunyahBusyReported = false;
        gunyahReadyReported = false;
        try {
            Daemon.debugLog("VM " + getName() + " runVM start (backend=" + inst.getClass().getSimpleName() + ")");
        } catch (Exception ignored) {
        }
        try {
            // image-source boot runs lbx here (scan + cached extract), so
            // backends only ever see resolved kernel/initrd/cmdline paths
            bootPlan = BootPlan.resolve(this, bootEntryOverride);
        } catch (Exception e) {
            Log.e(TAG, fmt("VM %s: boot resolution failed", getName()), e);
            try {
                Daemon.debugLog("VM " + getName() + ": boot resolution failed: " + e);
                Daemon.debugLog(android.util.Log.getStackTraceString(e));
            } catch (Exception ignored) {
            }
            var sio = getStream("stdio");
            if (sio != null)
                sio.appendBuffer(fmt("boot resolution failed: %s\n", e.getMessage()));
            exitCode = -1;
            setState(VMState.STOPPED);
            fireEvent("exited", null);
            return;
        } finally {
            bootEntryOverride = null;
        }
        if (bootPlan.entryFallback)
            fireEvent("boot_entry_fallback", null);
        VMStartResult result;
        try {
            result = inst.start();
        } catch (Exception e) {
            Log.e(TAG, fmt("VM %s: exception during start vm", getName()), e);
            result = new VMStartResult();
            result.setProcess(null);
        }
        try {
            Daemon.debugLog("VM " + getName() + ": start result success=" + result.isSuccess());
        } catch (Exception ignored) {
        }
        if (!result.isSuccess()) {
            exitCode = -1;
            setState(VMState.STOPPED);
            fireEvent("exited", null);
            return;
        }
        process = result.getProcess();
        for (var entry : inst.streams.entrySet()) {
            var stream = entry.getValue();
            if (stream.isReadable() && stream.getInputStream() != null)
                startReaderThread(vmId, stream);
        }
        setState(VMState.RUNNING);
        long ranFrom = System.currentTimeMillis();
        int code = process.waitFor();
        long ranForMs = System.currentTimeMillis() - ranFrom;
        try {
            Daemon.debugLog("VM " + getName() + ": crosvm exited code=" + code + " ran=" + ranForMs + "ms");
        } catch (Exception ignored) {
        }
        for (var stream : inst.streams.values()) {
            var reader = stream.getReaderThread();
            if (reader != null && reader.isAlive()) {
                try {
                    reader.join(5000);
                } catch (InterruptedException ignored) {
                }
            }
        }
        // Capture stderr/stdout for failed starts: crosvm may exit in ~50ms
        // (dominated by the dynamic linker failing to resolve a DT_NEEDED
        // lib) and the output is what names the missing library. The
        // reader threads above ran in parallel; after join their ring
        // buffers hold whatever crosvm wrote before exiting.
        try {
            if (code != 0) {
                var stderr = inst.streams.get("stderr");
                var stdout = inst.streams.get("stdout");
                var stderrBuf = stderr != null ? stderr.getBuffer() : "";
                var stdoutBuf = stdout != null ? stdout.getBuffer() : "";
                Daemon.debugLog(fmt("VM %s: exit code=%d (ran=%dms), stdout=%d bytes, stderr=%d bytes\n",
                    getName(), code, ranForMs, stdoutBuf.length(), stderrBuf.length()));
                if (!stderrBuf.isBlank())
                    Daemon.debugLog("VM %s stderr:\n" + stderrBuf);
                if (!stdoutBuf.isBlank())
                    Daemon.debugLog("VM %s stdout:\n" + stdoutBuf);
            }
        } catch (Exception ignored) {
        }
        process = null;
        exitCode = code;
        for (var stream : inst.streams.values()) {
            try {
                stream.close();
            } catch (Exception ignored) {
            }
        }
        // A guest-requested reset (crosvm exit 32) or a host-issued reboot both
        // relaunch the VM; an explicit user stop never does and wins over both.
        boolean wantRestart = !stoppedByUser && (code == CrosvmExit.RESET.getCode() || rebootRequested);
        // ... and so does a start that died because the memory it was given could not be pinned.
        // That is the VMM refusing to hand the hypervisor pages the host may still move, and it
        // is worth exactly one more attempt: the condition is a moment in time (the reserve had
        // not finished taking the previous VM's pages back, or the allocation drew from CMA), and
        // measured on device the identical configuration started cleanly on the retry. Beyond one
        // attempt it is not a moment, it is a shortage, and repeating would only hide it.
        // RUNNING is set the moment the process is spawned, so it says nothing about whether the
        // VM got off the ground: a pin refusal happens inside VM creation, seconds later. A start
        // that lasted is what clears the one-shot, so a VM that ran for an hour and then died can
        // still be retried, while a VM failing in three seconds cannot loop.
        if (code == 0 || ranForMs > PIN_RETRY_RESET_MS) pinRetryUsed = false;
        boolean pinFailure = !stoppedByUser && !wantRestart && code != 0 && !pinRetryUsed
            && exitLogSuggestsPinFailure();
        if (pinFailure) {
            pinRetryUsed = true;
            wantRestart = true;
            Log.w(TAG, fmt("VM %s exited on unpinnable memory; retrying once", getName()));
        }
        if (stoppedByUser && code != 0) {
            Log.i(TAG, fmt("VM %s stopped by user", getName()));
            exitCode = 0;
        } else {
            Log.i(TAG, fmt("VM %s exited with code %d", getName(), code));
        }
        cleanupTap();
        inst.cleanup();
        if (wantRestart) {
            rebootRequested = false;
            exitCode = -1;
            // Broadcast REBOOTING (not STOPPED) so clients render "rebooting" for the
            // whole relaunch window instead of flickering to a stopped row/button.
            // start() accepts REBOOTING, so the next transition is straight to STARTING.
            setState(VMState.REBOOTING);
            fireEvent("rebooting", null);
            Log.i(TAG, fmt("VM %s rebooting (exit code %d)", getName(), code));
            scheduleRelaunch();
            return;
        }
        nprocGuardResetBestEffort();
        setState(VMState.STOPPED);
        fireEvent("exited", null);
    }

    /**
     * Best-effort, run by the daemon once a VM's process has fully exited: ask nproc_guard to
     * recompute the app uid's RLIMIT_NPROC ucounts counter back to its true live count. crosvm
     * drops its real uid to the app's (setresuid, to reach the camera/mic/app-scoped files), and
     * on some kernels that real-uid switching leaves the per-uid NPROC accounting slightly off;
     * left to drift across many VM runs it eventually blocks the app from launching until a
     * reboot. Doing it here -- process gone, uid idle -- is the exact, race-free moment to correct
     * it. The guard module is loaded with this app's uid, so a bare "1" is enough; if it is not
     * loaded the sysfs node is absent and this is a no-op.
     */
    private static void nprocGuardResetBestEffort() {
        var reset = new File("/sys/kernel/nproc_guard/reset");
        if (!reset.exists())
            return;
        try (var os = new FileOutputStream(reset)) {
            os.write('1');
        } catch (Exception e) {
            Log.d(TAG, "nproc_guard reset skipped", e);
        }
    }

    // Relaunch off the worker thread: start() joins workerThread (this thread),
    // and the short sleep settles same-name TAP recreation before re-setup.
    /**
     * Whether this exit was the VMM refusing memory it could not pin (see crosvm's pin.rs).
     *
     * Read off the console rather than the exit code, because there is no distinct code for it:
     * crosvm reports a plain failure to create the VM. The two lines below are the ones that
     * distinguish it from every other start failure -- a bad disk path, a missing kernel -- which
     * must not be retried.
     */
    private boolean exitLogSuggestsPinFailure() {
        var stream = getStream("stdio");
        if (stream == null) return false;
        var log = stream.getBuffer();
        if (log == null) return false;
        return log.contains("GH-PIN[") && log.contains("cannot be long-term pinned");
    }

    private void scheduleRelaunch() {
        var t = new Thread(() -> {
            try {
                Thread.sleep(REBOOT_RELAUNCH_DELAY_MS);
            } catch (InterruptedException ignored) {
                return;
            }
            if (state != VMState.REBOOTING) return; // user changed state meanwhile
            // The VM we are relaunching has only just let go of its memory, and the huge-page
            // reserve takes a few seconds to get it back. Relaunching into that gap is the one
            // way a reboot turns into a dead VM: the pages come from ordinary movable memory
            // instead, the VMM refuses to hand memory it cannot pin to the hypervisor, and the
            // relaunch exits with ENOMEM (measured: reserve at 526 of 2542 pages when the
            // relaunch started, full again nine seconds later). Nobody is watching a reboot, so
            // it waits like any other background start -- see PoolPreflight.waitForPool.
            if (!PoolPreflight.waitForPool(item, PoolPreflight.RELAUNCH_ATTEMPTS,
                PoolPreflight.BACKGROUND_INTERVAL_MS, PoolPreflight.BACKGROUND_ACQUIRE_AT))
                Log.w(TAG, fmt("VM %s relaunching with the reserve still short", getName()));
            if (state != VMState.REBOOTING) return; // stopped while we waited
            if (!start()) {
                Log.w(TAG, fmt("VM %s relaunch failed", getName()));
                // Surface the failure as a real exit so attached consoles / UI stop
                // waiting for the reboot to come back. start() left us in REBOOTING,
                // so settle to STOPPED before the exit fires the correct final state.
                exitCode = -1;
                setState(VMState.STOPPED);
                fireEvent("exited", null);
            }
        }, fmt("VM-relaunch-%s", getId()));
        t.setDaemon(true);
        t.start();
    }

    private void cleanupTap() {
        var nets = requireNonNull(item.opt("networks", DataItem.newArray()));
        if (nets.isEmpty()) return;
        for (var iter : nets) {
            var nic = new VMNicConfig(iter.getValue());
            if (nic.getTapName() == null) continue;
            Log.i(TAG, fmt("Cleaning up TAP %s for VM %s", nic.getTapName(), getName()));
            detachNic(nic);
        }
    }

    private void startReaderThread(@NonNull String vmId, @NonNull ConsoleStream stream) {
        var streamName = stream.getName();
        if (!stream.isReadable()) return;
        var reader = new Thread(
            () -> readStream(vmId, stream),
            fmt("Reader-%s-%s", vmId, streamName)
        );
        reader.setDaemon(true);
        stream.setReaderThread(reader);
        reader.start();
    }

    private void addStreamData(@NonNull ConsoleStream stream, @NonNull byte[] data, int len) {
        stream.appendBuffer(data, 0, len);
        try {
            var extra = new JSONObject();
            extra.put("stream", stream.getName());
            extra.put("data", urlEncodeBytesAll(data, 0, len));
            fireEvent("output", extra);
        } catch (JSONException ignored) {
        }
    }

    private void addStreamData(@NonNull String name, @NonNull byte[] data, int len) {
        var stream = getStream(name);
        if (stream != null) addStreamData(stream, data, len);
    }

    private void readStream(@NonNull String vmId, @NonNull ConsoleStream stream) {
        byte[] buf = new byte[4096];
        var streamName = stream.getName();
        if (!stream.isReadable()) return;
        var fd = stream.getPosixReadFd();
        var is = stream.getInputStream();
        try {
            int n;
            while (true) {
                if (fd > 0) {
                    int pollRet = UnixHelper.nativePollIn(fd, 1000);
                    if (pollRet < 0) break;
                    if (pollRet == 0) continue;
                    n = UnixHelper.nativeRead(fd, buf, buf.length);
                    if (n <= 0) break;
                } else if (is != null) {
                    n = is.read(buf);
                    if (n <= 0) break;
                } else break;
                addStreamData(streamName, buf, n);
                if (streamName.equals("stdout") || streamName.equals("stderr"))
                    addStreamData("stdio", buf, n);
                if (streamName.equals("stderr") && !gunyahBusyReported) {
                    var log = stream.getBuffer();
                    if (log != null && log.contains("MEM_ACCEPT (error 0x15)")) {
                        gunyahBusyReported = true;
                        // Tell the UI now: the process can stay in D state after this line and
                        // never deliver the exit event the home card would otherwise wait for.
                        try {
                            var extra = new JSONObject();
                            extra.put("detail", "MEM_ACCEPT (error 0x15)");
                            fireEvent("gunyah_busy", extra);
                        } catch (JSONException ignored) {
                        }
                    }
                }
                if (streamName.equals("stderr") && !gunyahReadyReported) {
                    var log = stream.getBuffer();
                    if (log != null && log.contains("handing over to the payload")) {
                        gunyahReadyReported = true;
                        // The guest is starting; a warning from an older failed attempt is
                        // stale now. The home card reads this store on its next refresh.
                        fireEvent("gunyah_ready", null);
                    }
                }
                // TEMP DIAGNOSTIC: surface crosvm (and guest) text on the stderr stream into
                // the persistent daemon log -- the console view only keeps the last screenful
                // and the battery of logcat we cannot read never sees the process's last words.
                if (streamName.equals("stderr")) {
                    try {
                        Daemon.debugLog("VM " + getName() + " " + streamName + ": " +
                            new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim());
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception e) {
            Log.d(TAG, fmt("Stream reader %s for VM %s ended: %s", streamName, vmId, e.getMessage()));
        }
    }

    @NonNull
    public JSONObject toInfoJson() throws JSONException {
        var obj = item.toJson();
        obj.put("state", state.name());
        obj.put("pid", getPid());
        var streamNames = new JSONArray();
        for (var name : getBackendInstance().streams.keySet())
            streamNames.put(name);
        obj.put("streams", streamNames);
        return obj;
    }

    @NonNull
    static VMInstance getVMInstance(@NonNull VMInstanceStore store, @NonNull VMConfig config, @NonNull UUID vmId) {
        var inst = new VMInstance(store);
        inst.item.set(config.item);
        inst.setId(vmId.toString());
        return inst;
    }
}
