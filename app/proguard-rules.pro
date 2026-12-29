# Keep WebView JS interface methods intact while obfuscating internals
-keepattributes JavascriptInterface
-keepclassmembers class com.multibeat.app.MainActivity$NativeBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-optimizationpasses 5
-dontusemixedcaseclassnames
-repackageclasses 'mb'
-allowaccessmodification
