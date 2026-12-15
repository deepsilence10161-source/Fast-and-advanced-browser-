# Keep public methods annotated for WebView JavaScript bridge compatibility.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
