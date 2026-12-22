# 保留 WebView 桥接与主类：JS 通过 window.ACAndroid.* 调用，不能被混淆/删除
-keep class com.liting.kongtiao.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn androidx.**
