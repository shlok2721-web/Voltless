# ---- Privileged server -------------------------------------------------------------------
# Launched by name through `app_process ... com.voltless.priv.server.PrivServerMain`, so nothing
# references it from code and R8 would otherwise drop/rename it.
-keep class com.voltless.priv.server.PrivServerMain { public static void main(java.lang.String[]); }
# Whole privileged/IPC layer is tiny; keep it intact (Binder stubs, AIDL, reflection-heavy impl).
-keep class com.voltless.priv.** { *; }
-keep class com.voltless.priv.api.** { *; }

# ---- libadb-android (wireless debugging client) -----------------------------------------
-keep class io.github.muntashirakon.adb.** { *; }
-dontwarn io.github.muntashirakon.**
-dontwarn org.conscrypt.**
-dontwarn android.sun.**

# ---- BouncyCastle: only the X.509 builder/signer path is used (CertGenerator) -------------
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }

# ---- Misc ---------------------------------------------------------------------------------
-dontwarn kotlinx.coroutines.debug.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
