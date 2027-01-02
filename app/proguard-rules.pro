# The engine module ships its own keep rules for native methods.
# smbj picks ciphers, message handlers and listeners by reflection.
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-dontwarn javax.el.**
-dontwarn org.ietf.jgss.**
-dontwarn sun.security.x509.X509Key
-dontwarn org.slf4j.impl.**
-dontwarn javax.naming.**

-keepclasseswithmembernames class com.aidx.app.SceneNative { native <methods>; }
-keepclasseswithmembernames class com.aidx.app.LocalMediaNative { native <methods>; }
-keepclasseswithmembernames class com.aidx.app.IntroBookNative { native <methods>; }
