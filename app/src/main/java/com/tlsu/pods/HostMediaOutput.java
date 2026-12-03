// SPDX-License-Identifier: GPL-3.0-or-later
package com.tlsu.pods;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Supplies route-less paired AirPods using the host's Bluetooth media row. */
final class HostMediaOutput {
    private static final int CONNECTING = 1, DISCONNECTED = 2;
    private final Map<Object, String> rows = Collections.synchronizedMap(new WeakHashMap<>());
    private final ExecutorService io = Executors.newFixedThreadPool(2, task -> new Thread(task, "ColorPodsOutput"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ColorPodsModule module;
    private record Targets(Method list, Method connect, Method refresh, Constructor<?> row, Method state,
                           Field local, Field bluetooth, Field context, Method cache, Method find,
                           Field cachedDevice, Field device, Field routeInfo) {}
    private final Targets targets;
    private record Selection(String address, long token) {}
    private volatile Selection pending;

    private HostMediaOutput(ColorPodsModule module, Targets targets) {
        this.module = module;
        this.targets = targets;
    }

    static void install(ColorPodsModule module, ClassLoader loader) throws ReflectiveOperationException {
        if (Build.VERSION.SDK_INT < 34) return;
        Targets targets = resolve(loader);
        var picker = new HostMediaOutput(module, targets);
        module.hook(targets.connect()).intercept(chain -> {
            Object row = chain.getArg(0);
            String address = picker.rows.get(row);
            try {
                if (address != null && targets.routeInfo().get(row) == null) {
                    picker.select(chain.getThisObject(), row, address);
                    return null;
                }
                picker.cancel(chain.getThisObject());
            } catch (Exception e) { module.error("AirPods picker action failed", e); }
            return chain.proceed();
        });
        module.hook(targets.list()).intercept(chain -> {
            List<?> original = (List<?>) chain.getArg(0);
            List<?> devices = original;
            try { devices = picker.withPairedAirPods(chain.getThisObject(), original); }
            catch (Exception e) { module.error("Paired AirPods rows unavailable", e); }
            return devices == original ? chain.proceed() : chain.proceed(new Object[]{devices});
        });
        module.info("Native media output picker DexKit hooks installed");
    }

    private static Targets resolve(ClassLoader loader) throws ReflectiveOperationException {
        return new Targets(method(MediaOutputTargets.LIST, loader), method(MediaOutputTargets.CONNECT, loader),
                method(MediaOutputTargets.REFRESH, loader), required(MediaOutputTargets.CONSTRUCTOR,
                HostTargets.constructorOrNull(MediaOutputTargets.CONSTRUCTOR, loader)), method(MediaOutputTargets.STATE, loader),
                field(MediaOutputTargets.LOCAL, loader), field(MediaOutputTargets.BLUETOOTH, loader), field(MediaOutputTargets.CONTEXT, loader),
                method(MediaOutputTargets.CACHE, loader), method(MediaOutputTargets.FIND, loader), field(MediaOutputTargets.CACHED_DEVICE, loader),
                field(MediaOutputTargets.DEVICE, loader), field(MediaOutputTargets.ROUTE_INFO, loader));
    }

    private static Method method(String key, ClassLoader loader) throws ReflectiveOperationException {
        return required(key, HostTargets.methodOrNull(key, loader));
    }

    private static Field field(String key, ClassLoader loader) throws ReflectiveOperationException {
        return required(key, HostTargets.fieldOrNull(key, loader));
    }

    private static <T> T required(String key, T target) throws ReflectiveOperationException {
        if (target == null) throw new ReflectiveOperationException("Unresolved media output target: " + key);
        return target;
    }

    private List<?> withPairedAirPods(Object controller, List<?> original) throws ReflectiveOperationException {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) return original;
        Object localMedia = targets.local().get(controller);
        if (localMedia == null) return original;
        Object localBluetooth = targets.bluetooth().get(localMedia);
        if (localBluetooth == null) return original;
        Object cache = targets.cache().invoke(localBluetooth);
        if (cache == null) return original;
        Context context = (Context) targets.context().get(localMedia);
        if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            return original;
        var ids = new HashSet<String>();
        for (Object row : original) {
            if (targets.row().getDeclaringClass().isInstance(row)) {
                Object cached = targets.cachedDevice().get(row);
                if (cached != null && targets.device().get(cached) instanceof BluetoothDevice device) ids.add(device.getAddress());
            }
        }
        var devices = new ArrayList<Object>(original);
        for (BluetoothDevice device : adapter.getBondedDevices()) {
            String address = device.getAddress();
            if (ids.contains(address) || !AudioLinks.pairedAirPods(device)) continue;
            Object cached = targets.find().invoke(cache, device);
            if (cached == null) continue;
            Object row = targets.row().newInstance(context, cached, null, null, null, false);
            Selection selection = pending;
            if (selection != null && address.equals(selection.address())) setState(row, CONNECTING);
            rows.put(row, address);
            devices.add(row);
        }
        return devices.size() == original.size() ? original : devices;
    }

    private void select(Object controller, Object row, String address) throws ReflectiveOperationException {
        Selection existing = pending;
        if (existing != null && address.equals(existing.address())) return;
        Context context = (Context) targets.context().get(targets.local().get(controller));
        var selection = new Selection(address, SystemClock.elapsedRealtimeNanos());
        setState(row, CONNECTING);
        pending = selection;
        if (existing != null) restoreState(existing.address());
        refresh(controller);
        io.execute(() -> {
            boolean selected = false;
            try {
                Bundle request = BridgeClient.forDevice(address);
                request.putLong("token", selection.token());
                selected = new BridgeClient(context).request(BridgeClient.MEDIA_OUTPUT, request).getBoolean("selected");
            } catch (Exception e) { module.error("AirPods output reconnect failed", e); }
            boolean success = selected;
            main.post(() -> {
                if (pending != selection) return;
                pending = null;
                restoreState(address);
                refresh(controller);
                if (!success) Toast.makeText(context, "无法连接 AirPods，请重试", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void cancel(Object controller) throws ReflectiveOperationException {
        Selection selection = pending;
        if (selection == null) return;
        pending = null;
        restoreState(selection.address());
        Context context = (Context) targets.context().get(targets.local().get(controller));
        io.execute(() -> {
            try {
                Bundle request = new Bundle();
                request.putString("action", "cancel");
                request.putLong("token", selection.token());
                new BridgeClient(context).request(BridgeClient.MEDIA_OUTPUT, request);
            } catch (Exception e) { module.error("AirPods output cancellation failed", e); }
        });
    }

    private void restoreState(String address) {
        synchronized (rows) {
            rows.forEach((row, candidate) -> {
                if (!address.equals(candidate)) return;
                try { setState(row, DISCONNECTED); }
                catch (ReflectiveOperationException e) { module.error("AirPods picker row refresh failed", e); }
            });
        }
    }

    private void setState(Object row, int state) throws ReflectiveOperationException {
        targets.state().invoke(null, row, state);
    }

    private void refresh(Object controller) {
        try { targets.refresh().invoke(controller); }
        catch (ReflectiveOperationException e) { module.error("Media picker refresh failed", e); }
    }
}
