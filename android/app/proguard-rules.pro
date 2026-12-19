# Media3, Compose and Coil ship their own keep rules.

# NewPipeExtractor (YouTube Music) and the JavaScript engine it uses for YouTube's player code (same rules as NewPipe).
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
-keep class org.mozilla.javascript.* { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.javascript.engine.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.JavaToJSONConverters
-dontwarn org.mozilla.javascript.tools.**
-keep class javax.script.** { *; }
-dontwarn javax.script.**
-keep class jdk.dynalink.** { *; }
-dontwarn jdk.dynalink.**
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
-keep class org.ocpsoft.prettytime.i18n.Resources* { *; }

# Keep class names readable in crash reports (NewPipe does the same).
-dontobfuscate

# The whole YouTube side is kept as it is: R8 must not change code that only the release build runs.
# (A slightly bigger app, but what is tested is what ships.)
-keep class org.schabi.newpipe.extractor.** { *; }
-keep class com.grack.nanojson.** { *; }
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.protobuf.**
-keep class io.github.feignaine.graxear.YouTube* { *; }
