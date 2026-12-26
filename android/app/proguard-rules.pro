# Keep protocol & app data classes and kotlinx.serialization generated serializers
-keep class dev.blowunlock.protocol.** { *; }
-keep class dev.blowunlock.app.data.** { *; }
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.blowunlock.**$$serializer { *; }
-keepclassmembers class dev.blowunlock.** {
    *** Companion;
}
-keepclasseswithmembers class dev.blowunlock.** {
    kotlinx.serialization.KSerializer serializer(...);
}
