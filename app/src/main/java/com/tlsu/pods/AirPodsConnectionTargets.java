// SPDX-License-Identifier: GPL-3.0-or-later
package com.tlsu.pods;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindField;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.FieldMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.stream.Collectors;

import static com.tlsu.pods.DexQueries.*;
import static com.tlsu.pods.HostTargets.*;

/** Finds the native AACP owner from its socket reader, then follows the lifecycle methods. */
final class AirPodsConnectionTargets {
    private static final String SCOPE = DexKitHost.BLUETOOTH_EXT;
    private static final String DEVICE = "android.bluetooth.BluetoothDevice", SOCKET = "android.bluetooth.BluetoothSocket";
    private static final String CONTEXT = "android.content.Context", HANDLER = "android.os.Handler";
    private static final String[] DEVICE_ARGS = {DEVICE};

    private AirPodsConnectionTargets() {}

    static void register() {
        fingerprintMethod(BT_FACTORY_NEW_INSTANCE, DexKitHost.BLUETOOTH,
                new String[]{"java.lang.String", "java.lang.String"}, "java.lang.Object", 1, AirPodsConnectionTargets::extensionLoaders);
        fingerprintClass(BT_ENHANCER_CLASS, SCOPE, b -> b.findClass(new FindClass().matcher(new ClassMatcher()
                .superClass("android.bluetooth.IOplusBluetooth$Stub").usingEqStrings("com.oplus.permission.safe.BLUETOOTH"))));
        fingerprintClass(EXT_MANAGER_CLASS, SCOPE, b -> List.of(reader(b).getDeclaredClass()));
        fingerprintMethod(EXT_MANAGER_HANDLE, SCOPE, new String[]{SOCKET, DEVICE}, "void", 0,
                b -> List.of(reader(b)));
        fingerprintMethod(EXT_MANAGER_PARSE, SCOPE, new String[]{"[B", "int", DEVICE}, "void", 0, b -> {
            MethodData reader = reader(b);
            return filter(reader.getInvokes(), m -> shape(m, reader.getDeclaredClassName(), "void", "byte[]", "int", DEVICE));
        });
        fingerprintMethod(EXT_MANAGER_CONNECT, SCOPE, DEVICE_ARGS, "void", 0, b -> List.of(connect(b)));
        fingerprintMethod(EXT_MANAGER_RECONNECT, SCOPE, DEVICE_ARGS, "void", 0, b -> List.of(reconnect(b)));
        fingerprintMethod(EXT_MANAGER_CLOSE, SCOPE, DEVICE_ARGS, "void", 0, b -> methods(b,
                new MethodMatcher().declaredClass(owner(b)).paramTypes(DEVICE).returnType("void")
                        .addInvoke(invoke(SOCKET, "close", "void"))));
        fingerprintMethod(EXT_MANAGER_SOCKET, SCOPE, DEVICE_ARGS, SOCKET, 0, b -> methods(b,
                new MethodMatcher().declaredClass(owner(b)).paramTypes(DEVICE).returnType(SOCKET)));
        fingerprintMethod(EXT_MANAGER_IDENTIFY, SCOPE, DEVICE_ARGS, "boolean", 0, b -> {
            MethodData reconnect = reconnect(b);
            String owner = reconnect.getDeclaredClassName();
            MethodData uuidCheck = one(filter(reconnect.getInvokes(), m -> shape(m, owner, "boolean", DEVICE)));
            return filter(uuidCheck.getCallers(), m -> shape(m, owner, "boolean", DEVICE)
                    && filter(m.getInvokes(), call -> shape(call, owner, "boolean", DEVICE)).size() == 2);
        });
        fingerprintField(EXT_MANAGER_INSTANCE, SCOPE, null, b -> {
            String owner = owner(b);
            return b.findField(new FindField().matcher(new FieldMatcher().declaredClass(owner).type(owner).modifiers(Modifier.STATIC)));
        });
        fingerprintField(EXT_MANAGER_CONTEXT, SCOPE, CONTEXT, b -> instanceFields(b, CONTEXT));
        fingerprintField(EXT_MANAGER_WORKER, SCOPE, HANDLER, b -> instanceFields(b, HANDLER));
    }

    private static List<MethodData> extensionLoaders(DexKitBridge b) {
        var loaders = methods(b, new MethodMatcher().paramTypes("java.lang.String", "java.lang.String")
                .returnType("java.lang.Object").modifiers(Modifier.STATIC)
                .addInvoke(invoke("dalvik.system.BaseDexClassLoader", "addDexPath", "void", "java.lang.String")));
        // Other Oplus factories share this loader shape; its caller supplies the Bluetooth extension jar path.
        var callers = methods(b, new MethodMatcher().paramTypes().usingEqStrings(DexKitHost.BLUETOOTH_EXT_JAR));
        return filter(loaders, loader -> callers.stream().anyMatch(call -> call.getInvokes().contains(loader)));
    }

    private static List<?> instanceFields(DexKitBridge b, String type) {
        return b.findField(new FindField().matcher(new FieldMatcher().declaredClass(owner(b)).type(type)))
                .stream().filter(f -> !Modifier.isStatic(f.getModifiers())).collect(Collectors.toList());
    }

    private static MethodData reader(DexKitBridge b) {
        return one(methods(b, new MethodMatcher().paramTypes(SOCKET, DEVICE).returnType("void")
                .addInvoke(invoke(SOCKET, "getInputStream", "java.io.InputStream"))
                .addInvoke(invoke("java.io.InputStream", "read", "int", "byte[]"))));
    }

    private static String owner(DexKitBridge b) { return reader(b).getDeclaredClassName(); }

    private static MethodData connect(DexKitBridge b) {
        return one(methods(b, new MethodMatcher().declaredClass(owner(b)).paramTypes(DEVICE).returnType("void")
                .usingEqStrings("socket already connected or connecting for device")
                .addInvoke(invoke("java.lang.Thread", "start", "void"))));
    }

    private static MethodData reconnect(DexKitBridge b) {
        MethodData connect = connect(b);
        var bonded = methods(b, new MethodMatcher().declaredClass(connect.getDeclaredClassName()).paramTypes(DEVICE)
                .returnType("void").usingNumbers(12).addInvoke(invoke(DEVICE, "getBondState", "int")));
        return one(filter(bonded, m -> m.getInvokes().contains(connect)));
    }
}
