# ---- Privileged server -------------------------------------------------------------------
# Launched by name through `app_process ... com.voltless.priv.server.PrivServerMain`, so nothing
# references it from code and R8 would otherwise drop/rename it.
-keep class com.voltless.priv.server.PrivServerMain { public static void main(java.lang.String[]); }
# Whole privileged/IPC layer is tiny; keep it intact (Binder stubs, AIDL, reflection-heavy impl).
-keep class com.voltless.priv.** { *; }
-keep class com.voltless.priv.api.** { *; }

# ---- Shizuku wire protocol ------------------------------------------------------------------
# BinderContainer is unparcelled by *name* inside client apps, and the AIDL stubs/descriptors are
# the contract itself; none of it may be renamed or stripped.
-keep class moe.shizuku.** { *; }

# ---- libadb-android (wireless debugging client) -----------------------------------------
-keep class io.github.muntashirakon.adb.** { *; }
-dontwarn io.github.muntashirakon.**
# libadb loads this by Class.forName("org.conscrypt.OpenSSLProvider"); without it R8 drops the class,
# libadb silently falls back to the platform TLS and pairing fails.
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-keep class io.github.muntashirakon.adb.** { *; }
-keep class io.github.muntashirakon.spake2.** { *; }
-keep class com.github.muntashirakon.** { *; }
-dontwarn com.github.muntashirakon.**
-dontwarn android.sun.**

# ---- BouncyCastle: only the X.509 builder/signer path is used (CertGenerator) -------------
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**

# ---- Misc ---------------------------------------------------------------------------------
-dontwarn kotlinx.coroutines.debug.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
