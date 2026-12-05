# Preserve NewPipeExtractor, Rhino JS engine, TAndroidLame native LAME encoder, and ASM/compat bridges under R8
-keep class org.schabi.newpipe.** { *; }
-dontwarn org.schabi.newpipe.**

-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**

-keep class com.naman14.androidlame.** { *; }
-dontwarn com.naman14.androidlame.**
-dontwarn javax.script.**
-dontwarn java.beans.**

-keep class kotlin.Metadata { *; }
-keep class *UrlCodecCompat { *; }
-keep class com.example.mydownloader.UrlCodecCompat { *; }

# Keep Gson, TypeToken generic signatures, and app data models under R8 full mode
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.TypeAdapter
-keep class * implements com.google.gson.TypeAdapterFactory
-keep class * implements com.google.gson.JsonSerializer
-keep class * implements com.google.gson.JsonDeserializer
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

-keep class com.example.mydownloader.DownloadCandidate { *; }
-keep class com.example.mydownloader.FileInfo { *; }
-keep class com.example.mydownloader.DownloadItem { *; }
-keep enum com.example.mydownloader.DownloadStatus { *; }
-keep enum com.example.mydownloader.FileCategory { *; }
-keep enum com.example.mydownloader.MediaGroup { *; }
-keep class com.example.mydownloader.BrowserHistoryItem { *; }
-keep class com.example.mydownloader.BrowserBookmark { *; }
-keep class com.example.mydownloader.TabsAndBookmarksBottomSheet$TabSummary { *; }
-keep enum com.example.mydownloader.SearchEngine { *; }
-keep enum com.example.mydownloader.UniversalSafeSearch { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,Exceptions
