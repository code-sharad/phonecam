# Keep BouncyCastle ASN.1 / provider classes if minification is ever enabled.
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }
-keep class com.phonecam.companion.Protocol { *; }
