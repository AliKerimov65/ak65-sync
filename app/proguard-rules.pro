# Android — только viewer/пульт. R8 удаляет недостижимые server-only классы
# из общего engine-core; серверный shadowJar эти правила не использует.
# Имена и строки сохраняем для читаемых краш-отчётов и проверки состава APK.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.crypto.tink.**

# В viewer нет локальных траекторий и советника. ActaBotManager.get() в общем
# engine-core регистрирует эти серверные hook'и безусловно; без правила R8
# удерживает цепочку TrajectoryTracker → PositionAdvisor → AdvisorPowers →
# ScannerOrderEngine. Утверждение применяется ТОЛЬКО к Android APK: вызовы
# viewer не использует, а server shadowJar эти правила не читает.
-assumenosideeffects class com.cryptobot.app.engine.TrajectoryTracker {
    public void registerProvider(...);
    public void attach();
}

# Диагностика фактического пути удержания в журнале CI.
-whyareyoukeeping class com.cryptobot.app.engine.ScannerOrderEngine { *; }
