-keepclasseswithmembernames class * { native <methods>; }
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
# ML Kit finds these by name, and its native code calls back into its own classes.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
-keep class com.google.mlkit.nl.translate.** { *; }
