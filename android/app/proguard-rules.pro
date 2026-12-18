# SPDX-License-Identifier: AGPL-3.0-or-later
# kotlinx.serialization: keep the API models' serializers.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class org.simpleapb.app.data.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class org.simpleapb.app.data.**$$serializer { *; }
