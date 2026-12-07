-keepattributes *Annotation*, InnerClasses
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keep,includedescriptorclasses class com.agentr.**$$serializer { *; }
-keepclassmembers class com.agentr.** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }
# Shizuku newProcess is invoked reflectively
-keep class rikka.shizuku.Shizuku { *; }
