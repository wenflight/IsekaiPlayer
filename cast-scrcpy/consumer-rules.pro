# Keep dadb & scrcpy module classes safe under R8
-keep class dadb.** { *; }
-dontwarn dadb.**
-keep class com.isekaicast.scrcpy.** { *; }
