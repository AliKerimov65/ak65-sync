# Android — только viewer/пульт. R8 удаляет недостижимые server-only классы
# из общего engine-core; серверный shadowJar эти правила не использует.
# Имена и строки сохраняем для читаемых краш-отчётов и проверки состава APK.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.crypto.tink.**
