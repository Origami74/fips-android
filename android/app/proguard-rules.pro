# Rust reaches into Kotlin over JNI by class and method name, which R8 can't
# see.

# The JNI entry points (Java_org_fips_node_FipsNative_*,
# Java_org_fips_node_core_NativeCore_*) bind by class and method name.
-keep class org.fips.node.FipsNative { *; }
-keep class org.fips.node.core.NativeCore { *; }

# BleRadio: rust/src/ble_bridge_jni.rs holds a reference to it and calls
# listen, connect, startAdvertising, stopAdvertising, startScanning,
# stopScanning, closeChannel and requestRebuild by name and signature.
-keep class org.fips.node.ble.BleRadio { public *; }
