# Rust calls nothing in Kotlin, but Kotlin's external functions must keep
# their names so the JNI symbols (Java_org_fips_node_FipsNative_*) resolve.
-keepclasseswithmembernames class org.fips.node.FipsNative {
    native <methods>;
}
