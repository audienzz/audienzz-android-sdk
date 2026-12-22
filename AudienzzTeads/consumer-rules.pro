# The core SDK finds the Teads partner by class name and reads its Kotlin object INSTANCE.
-keep class org.audienzz.mobile.teads.TeadsMediationPartner {
    public static ** INSTANCE;
}

# The Teads SDK reads the advertising ID through Huawei's library when the app includes it.
# Without it, R8 would stop a minified release build on the missing Huawei classes.
-dontwarn com.huawei.hms.ads.identifier.**
