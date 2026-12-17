-keep class org.mozilla.geckoview.** { *; }
-keep class org.mozilla.gecko.** { *; }
-keepclassmembers,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.kaios.runner.bridge.** { *; }
-dontwarn java.beans.**
