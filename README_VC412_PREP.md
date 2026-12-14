# vc412-prep — НЕ МЕРЖИТЬ В main

Ветка-носитель патча vc412 (R413/heartbeat), создана через GitHub MCP на мёртвой
песочнице (14.12.2026). База — main на уровне vc407 source, поэтому ветка
НЕ ПОЛНАЯ: в ней нет исходников vc408 (Б2 v2) и vc409–vc411 (IHG BASKET-HEDGE +
hotfixes). Слияние в main опубликовало бы УРОВЕНЬ ОТКАТА.

Назначение ветки:
1. Зафиксировать проверенные правки, идентичные канону vc411
   (DirectionEngine.kt не менялся с vc397 — патч переносится 1:1).
2. Дать CI-точку верификации, когда платформа оживёт.

Полный цикл vc412 (после восстановления песочницы):
применить оставшиеся правки в локальном каноне
/mnt/agents/output/cryptobot_work/CryptoBotApp (heartbeat Б1–Б4, versionCode 412 /
7.18.3) → buildlocal_vc370.sh test → debug → ak65_release.sh до VERIFY_OK.

Детали — docs/VC412_SPEC.md на main.
