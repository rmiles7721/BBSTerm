# The SSH library finds its ciphers and compressors by class name.
-keep class com.trilead.ssh2.crypto.** { *; }
-keep class com.trilead.ssh2.compression.** { *; }
# Compile-time annotations in Tink (used by the SSH library) that aren't shipped.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
