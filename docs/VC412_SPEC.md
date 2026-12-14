# VC412 — спецификация патча (общая память проекта BybitBot-00)

**Статус:** патч собран на ветке `vc412-prep` (носитель), **main НЕ тронут кодом** (CI безопасен: пуш только в docs/ и корневые .md). Релиз — ТОЛЬКО после восстановления песочницы, через локальный канон.

**Дата:** 14.12.2026 · Решение Ali: «Утверждаю! Только сделай по самому короткому маршруту»

## Итоги аудита входов (почему 0 сделок + конфликт UI)

R413 «ДИВИЗОР НАПРАВЛЕНИЯ» заявлен в UI фильтром ВХОДА, но в коде имел и режим принудительного ЗАКРЫТИЯ позиций (`ИНВАЛИДАЦИЯ_ТФ`) — противоречие UI/логике. Дополнительно найден баг truth-table:

```kotlin
// БЫЛО (баг): при dir=0 (разнобой) и шорте выражение true → шорт разрешён
fun allow(dir: Int?, longSide: Boolean): Boolean =
    dir == null || (dir > 0) == longSide

// СТАЛО:
fun allow(dir: Int?, longSide: Boolean): Boolean =
    dir == null || (dir == 1 && longSide) || (dir == -1 && !longSide)
```

Плюс: при песочнице-мёртвой нет журнальной диагностики «скан работает, входов нет» — добавлен heartbeat «СКАН».

## Состав патча (4 пункта плана)

1. **DirectionEngine.allow** — truth-table fix (выше) + `DirectionEngineTest.kt` (4 теста, 8 комбинаций null/1/−1/0 × long/short, backtick-имена). Файлы: `engine/DirectionEngine.kt`, `test/.../DirectionEngineTest.kt`.
2. **Б3/Б4 ИНВАЛИДАЦИЯ_ТФ → shadow**: позиция НЕ закрывается при противоречии согласия 1H/4H. Одна запись «ТФ-ТЕНЬ» на смену состояния (включение/восстановление), маркер `tfInvalid` в Position, persist/restore (`"tfi"`), сброс состояния при восстановлении согласия. Структурные стоп/reclaim/TP/стагнация/дизастер-кеп НЕ тронуты. Без `continue` — выходы внизу цикла не пропускаются.
3. **Heartbeat «СКАН»** (троттлинг 5 мин) в Б3 и Б4: позиции+pending/слоты, живые свипы (Б4), воронка (Б3), закрыто сегодня, нетто, R413-reject, REST-ошибки, режим (discovery/MANAGE ONLY). Direction state (`DirectionEngine.dirText`) на ЗАЯВКЕ и ВХОДЕ (Б4).
4. **Shadow-учёт R413-rejected**: счётчик `r413Rejects` (сброс в rollDay), учёт в heartbeat; reject-логи уже существуют («ПРОПУСК … (R413)»).

## Коммиты на vc412-prep

| Файл | Коммит | Примечание |
|---|---|---|
| DirectionEngine.kt | 61370204 | truth-table + документация |
| DirectionEngineTest.kt | 4f0ccca2 | 4 JVM-теста |
| B3Capsule.kt | f6e12a4a → d4296da9 | shadow + heartbeat + r413Rejects (второй коммит — убран лишний `continue`) |
| B4Capsule.kt | 37553507 | shadow + heartbeat + r413Rejects + direction state на заявке/филе |
| README_VC412_PREP.md (main) | 8cdc12dd | предупреждение «НЕ МЕРЖИТЬ» |

## Маршрут завершения (только после восстановления песочницы)

1. Перенести 4 файла с `vc412-prep` в локальный канон `/mnt/agents/output/cryptobot_work/CryptoBotApp` **1:1** (удалённые Б3/Б4 идентичны локальным — vc408–411 их не меняли).
2. Heartbeat Б1 и Б2 — в локальном каноне (Б2 v2 и IHG vc409–411 на remote отсутствуют, удалённо недостижимы).
3. versionCode 412 / versionName 7.18.3.
4. `bash /mnt/agents/output/buildlocal_vc370.sh test` → JVM-тесты зелёные → `debug` → `bash /mnt/agents/output/ak65_release.sh <apk> 412 7.18.3 "notes"` до VERIFY_OK (runbook: publish-runbook; секреты не печатать).

**ВАЖНО:** пуш `app/**` в main триггерит CI-публикацию из устаревшего vc407 source (откат). Перенос в main делает только скрипт публикации из локального канона.

## Блокировки

- Песочница мёртва полностью (shell/ipython/read_file) — сборка, тесты, публикация vc412 невозможны до восстановления.
- Сервис памяти: чтение живо, запись `not_found` — эта спецификация и есть общая память до починки записи.
