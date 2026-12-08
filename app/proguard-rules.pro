# Services, receivers and activities are kept via the manifest.

# Vosk (the wake word's speech engine) is reached through JNA, which works by reflection.
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keep class org.vosk.** { *; }
# JNA mentions desktop (AWT) classes that Android doesn't have; they're never used here.
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
