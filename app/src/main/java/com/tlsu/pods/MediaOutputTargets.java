// SPDX-License-Identifier: GPL-3.0-or-later
package com.tlsu.pods;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindField;
import org.luckypray.dexkit.query.matchers.FieldMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import java.lang.reflect.Modifier;
import java.util.List;

import static com.tlsu.pods.DexQueries.*;

/** Follow the route list and the platform's native construction of a Bluetooth row without a route. */
final class MediaOutputTargets {
    static final String LIST = "output.list", CONNECT = "output.connect", REFRESH = "output.refresh";
    static final String CONSTRUCTOR = "output.row.constructor", STATE = "output.row.state";
    static final String LOCAL = "output.localManager", BLUETOOTH = "output.localBluetooth", CONTEXT = "output.context";
    static final String CACHE = "output.cache", FIND = "output.cache.find";
    static final String CACHED_DEVICE = "output.row.cachedDevice", DEVICE = "output.cachedDevice.device";
    static final String ROUTE_INFO = "output.row.routeInfo";

    private static final String SCOPE = DexKitHost.SYSTEM_UI;
    private static final String CTX = "android.content.Context", BT = "android.bluetooth.BluetoothDevice";
    private static final String ROUTE = "android.media.MediaRoute2Info", LIST_TYPE = "java.util.List";
    private static final String[] ROW_PARAMS = {CTX, null, ROUTE, null, "android.media.RouteListingPreference$Item", "boolean"};

    private MediaOutputTargets() {}

    static void register() {
        HostTargets.fingerprintMethod(LIST, SCOPE, new String[]{LIST_TYPE}, "void", 0, MediaOutputTargets::listCallbacks);
        HostTargets.fingerprintMethod(CONNECT, SCOPE, new String[]{null}, "void", 0, MediaOutputTargets::connectMethods);
        HostTargets.fingerprintMethod(REFRESH, SCOPE, new String[0], "void", 0, MediaOutputTargets::refreshMethods);
        HostTargets.fingerprintConstructor(CONSTRUCTOR, SCOPE, ROW_PARAMS, b -> List.of(row(b)));
        HostTargets.fingerprintMethod(STATE, SCOPE, new String[]{null, "int"}, "void", 1, b -> {
            MethodData connect = one(connectMethods(b));
            return filter(connect.getInvokes(), m -> shape(m, null, "void", connect.getParamTypeNames().get(0), "int"));
        });
        HostTargets.fingerprintField(LOCAL, SCOPE, null, b -> {
            String controller = controller(b), local = localConnect(b).getDeclaredClassName();
            MethodData start = one(methods(b, new MethodMatcher().declaredClass(controller).returnType("void")
                    .usingEqStrings("startScan()")));
            return fields(start, controller, local, true);
        });
        HostTargets.fingerprintField(BLUETOOTH, SCOPE, null, b ->
                fields(muting(b), localConnect(b).getDeclaredClassName(), cache(b).getDeclaredClassName(), true));
        HostTargets.fingerprintField(CONTEXT, SCOPE, CTX, b ->
                fields(muting(b), localConnect(b).getDeclaredClassName(), CTX, true));
        HostTargets.fingerprintMethod(CACHE, SCOPE, new String[0], null, 0, b -> List.of(cache(b)));
        HostTargets.fingerprintMethod(FIND, SCOPE, new String[]{BT}, null, 0, b -> List.of(find(b)));
        HostTargets.fingerprintField(CACHED_DEVICE, SCOPE, null, b -> {
            MethodData row = row(b);
            return fields(row, row.getDeclaredClassName(), row.getParamTypeNames().get(1), false);
        });
        HostTargets.fingerprintField(ROUTE_INFO, SCOPE, ROUTE, b -> {
            MethodData row = row(b);
            String mediaDevice = localConnect(b).getParamTypeNames().get(0);
            MethodData parent = one(filter(row.getInvokes(), m -> m.getName().equals("<init>")
                    && shape(m, mediaDevice, "void", CTX, ROUTE,
                    row.getParamTypeNames().get(3), ROW_PARAMS[4])));
            return fields(parent, parent.getDeclaredClassName(), ROUTE, false);
        });
        HostTargets.fingerprintField(DEVICE, SCOPE, BT, b -> {
            String cachedDevice = row(b).getParamTypeNames().get(1);
            return b.findField(new FindField().matcher(new FieldMatcher().declaredClass(cachedDevice).type(BT)));
        });
    }

    private static MethodData deferred(DexKitBridge b) {
        return one(methods(b, new MethodMatcher().paramTypes().returnType("void")
                .usingEqStrings("refreshDataSetIfNeeded: apply deferred cached=")));
    }

    private static String controller(DexKitBridge b) { return deferred(b).getDeclaredClassName(); }

    private static List<MethodData> listCallbacks(DexKitBridge b) {
        MethodData deferred = deferred(b);
        String owner = deferred.getDeclaredClassName();
        MethodData build = one(filter(deferred.getInvokes(), m -> shape(m, owner, "void", LIST_TYPE)));
        return filter(build.getCallers(), m -> !m.equals(build) && shape(m, owner, "void", LIST_TYPE)
                && Modifier.isPublic(m.getModifiers()));
    }

    private static MethodData localConnect(DexKitBridge b) {
        return one(methods(b, new MethodMatcher().paramCount(2).returnType("boolean")
                .usingEqStrings("connectDevice() this device is already connected! : ")));
    }

    private static List<MethodData> connectMethods(DexKitBridge b) {
        String mediaDevice = localConnect(b).getParamTypeNames().get(0);
        return methods(b, new MethodMatcher().declaredClass(controller(b)).paramTypes(mediaDevice)
                .returnType("void").usingNumbers(1)
                .addInvoke(new MethodMatcher().paramTypes(mediaDevice, "int").returnType("void"))
                .addInvoke(new MethodMatcher().name("execute").paramTypes("java.lang.Runnable").returnType("void")));
    }

    private static List<MethodData> refreshMethods(DexKitBridge b) {
        String local = localConnect(b).getDeclaredClassName();
        MethodData controllerList = one(listCallbacks(b));
        String owner = controllerList.getDeclaredClassName();
        // The callback interface comes from the local manager's own list dispatch. Its no-argument
        // callback with a body in the controller is the change notification; the other is a no-op.
        MethodData dispatch = one(methods(b, new MethodMatcher().declaredClass(local).paramTypes().returnType("void")
                .addInvoke(new MethodMatcher().name(controllerList.getName()).paramTypes(LIST_TYPE).returnType("void"))));
        MethodData callback = one(filter(dispatch.getInvokes(), m -> m.getName().equals(controllerList.getName())
                && shape(m, null, "void", LIST_TYPE)));
        var callbacks = methods(b, new MethodMatcher().declaredClass(callback.getDeclaredClassName()).paramTypes().returnType("void"));
        return filter(methods(b, new MethodMatcher().declaredClass(owner).paramTypes().returnType("void")), m ->
                callbacks.stream().anyMatch(cb -> cb.getName().equals(m.getName())) && !m.getInvokes().isEmpty());
    }

    private static MethodData muting(DexKitBridge b) {
        return one(methods(b, new MethodMatcher().paramTypes().returnType(localConnect(b).getParamTypeNames().get(0))
                .addInvoke(invoke("android.media.AudioManager", "getMutingExpectedDevice", "android.media.AudioDeviceAttributes"))));
    }

    private static MethodData row(DexKitBridge b) {
        return one(filter(muting(b).getInvokes(), m -> {
            var params = m.getParamTypeNames();
            return m.getName().equals("<init>") && params.size() == ROW_PARAMS.length && CTX.equals(params.get(0))
                    && ROUTE.equals(params.get(2)) && ROW_PARAMS[4].equals(params.get(4)) && "boolean".equals(params.get(5));
        }));
    }

    private static MethodData find(DexKitBridge b) {
        String cached = row(b).getParamTypeNames().get(1);
        return one(filter(muting(b).getInvokes(), m -> shape(m, null, cached, BT)));
    }

    private static MethodData cache(DexKitBridge b) {
        String cache = find(b).getDeclaredClassName();
        return one(filter(muting(b).getInvokes(), m -> shape(m, null, cache)));
    }
}
