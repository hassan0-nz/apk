# R8 / ProGuard rules for Light War release builds (isMinifyEnabled = true)
# CameraX and Google Play Services ship their own consumer proguard rules.
# Preserve line numbers for crash diagnostics without disabling shrinking.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
