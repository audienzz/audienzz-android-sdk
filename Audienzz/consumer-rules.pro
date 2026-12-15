# GMA request targeting isolation locates fields by type and object identity, not their names.
# Do not inline or eliminate the state holder / targeting Bundle during application shrinking.
-keepclassmembers,allowobfuscation class com.google.android.gms.ads.AdRequest {
    <fields>;
}
-keepclassmembers,allowobfuscation class com.google.android.gms.ads.internal.client.** {
    android.os.Bundle *;
}

# Prebid's MAX adapters (a transitive dependency) reference AppLovin, which this SDK excludes on
# purpose. Without this, R8 stops an app's minified release build on the missing AppLovin classes.
-dontwarn com.applovin.**
