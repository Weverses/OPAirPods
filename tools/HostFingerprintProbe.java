// SPDX-License-Identifier: GPL-3.0-or-later
package com.tlsu.pods;

import org.luckypray.dexkit.DexKitBridge;

/** Read-only device probe: run production queries against supplied APKs via app_process. */
public final class HostFingerprintProbe {
    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        int failures = 0;
        for (int i = 1; i < args.length; i++) {
            String[] input = args[i].split("=", 2);
            try (DexKitBridge bridge = DexKitBridge.create(input[1])) {
                bridge.setThreadNum(2);
                int checked = 0;
                System.out.println("Host archive " + args[i]);
                for (String key : HostTargets.registeredKeys()) {
                    if (!HostTargets.hasFingerprint(key) || !input[0].equals(HostTargets.scopeOf(key))) continue;
                    checked++;
                    try {
                        var hits = HostTargets.fingerprintMatches(key, bridge);
                        if (hits.size() == 1) {
                            System.out.println("PASS " + key + " " + hits.get(0));
                        } else {
                            failures++;
                            System.out.println("FAIL " + key + " count=" + hits.size() + " " + hits);
                        }
                    } catch (Exception failure) {
                        failures++;
                        System.out.println("FAIL " + key + " " + failure);
                    }
                }
                System.out.println("Checked " + checked + " production fingerprints");
                if (checked == 0) throw new AssertionError("No fingerprints registered for " + input[0]);
            }
        }
        if (failures != 0) throw new AssertionError(failures + " fingerprint failures");
    }
}
