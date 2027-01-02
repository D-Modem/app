# The native library registers NativeModem's natives by name and finds its
# static on* callbacks by name (app/src/main/cpp/jni.cpp): keep them all as
# they are. If R8 removes one, JNI_OnLoad fails and "Start modem" crashes.
# tools/jni_keep_check.py examines this after each release build.
-keep class org.dmodem.app.android.NativeModem {
    native <methods>;
    static void on*(...);
}

# SSH: libdmodem_ssh_jni's JNI functions are named after NativeSsh's natives
-keep class org.dmodem.app.android.ssh.NativeSsh { native <methods>; }

# BouncyCastle finds its algorithms by name (JCA providers, factories) at
# run time: keep them whole.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.pqc.jcajce.provider.** { *; }
-dontwarn javax.naming.**
-dontwarn org.slf4j.impl.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.login.**
-dontwarn org.bouncycastle.**

# the local shell's pseudo-terminals: libdmodem_pty's JNI functions are named after these
-keep class org.dmodem.app.android.local.Pty { native <methods>; }
