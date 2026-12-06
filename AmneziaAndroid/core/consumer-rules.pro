# kotlinx.serialization — keep generated serializers for models in this module
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class org.amnezia.core.**$$serializer { *; }
-keepclassmembers class org.amnezia.core.** { *** Companion; }
-keepclasseswithmembers class org.amnezia.core.** { kotlinx.serialization.KSerializer serializer(...); }

# AmneziaWG NDK / JNI keep rules
-dontwarn javax.annotation.**
-keep class org.amnezia.awg.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# JSch loads its ciphers, KEX and auth classes by name (Class.forName on config strings) and
# ships no R8 rules: without this the SSH server manager fails in release builds.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.bouncycastle.**
-dontwarn com.sun.jna.**
-dontwarn org.newsclub.**
-dontwarn org.slf4j.**
-dontwarn org.apache.logging.log4j.**
