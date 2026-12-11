# План R55 — полная переработка IHG-бота по ТЗ R54

Задача пользователя (дословно): «Теперь на основании данного ТЗ, полностью переписать Бот вкладки Боты».
Основание: /mnt/agents/output/ТЗ_R54_IHG-динамическая-лестница.docx (§4.1–4.7). Код v4.47.0, тестовая база 578.

## Стадия 0 — Разведка
- IhgManager (исполнение действий, контекст, фандинг, сверки), BotsScreen (карточка IHG), Prefs (конфиг), список тестов IHG.
- Скилл vibecoding-general-swarm (обязателен для кодовых задач) — прочитать, применить к ритуалу проекта.

## Стадия 1 — Ядро (IhgModels.kt + IhgEngine.kt)
- §4.7 конфиг: progressiveRho=1.25, legSizeLambda=0.85, ladderBudgetPct=6.0, minProfitPct=0.10, pendingDepth=2, adaptiveK=true, maxLegsPerSideHard=12, classicMode=false; maxPosPerSide deprecated.
- §4.2 прогрессивные вехи E_i от текущей цены, снап к базовой линейке lvlOf/lvlPrice.
- §4.1 динамический N_max по бюджету 6% (итерация по формуле лестницы), λ-дегрессия маржи ноги, M=2 отложенных входа; sideCapGuard удалить; 🔒/🔓 удалить.
- §4.3 net-plus пол TP (2·maker+2·slip+(fundingAlloc+прогноз)/notional+minProfit), цель = max(ступенька E_{i-1}, пол); скретч-плюс (пол+½minProfit); «дожать-закрыть» к полу.
- §4.4 adaptiveK к полосе g/ATR [0.7,1.2] (kCur, пересчёт 4ч), g_min_dyn = econFloor·1.2, классы A/B/C по ATR15 p50 (авто), режимный множитель до пола.
- §4.5 риск-рамки без изменений (тормоз −8%, kill −3%, liq 25%, deep-cut −15%, фандинг-стоп); R48 порог в вехах.
- Состояние/восстановление: новые поля + совместимость со старыми снапшотами.

## Стадия 2 — Оффлайн-реплика (python)
- Порт новой математики (вехи, N_max по бюджету, net-plus пол, adaptiveK); сверка N_max с таблицей T5 ТЗ (g=0.3/0.5%, ρ=1.25/1.40 → 4/6/8/10).
- Реплей As-Is vs To-Be на выгрузке R54 (BTC, ETH, SOXL, COTI) → метрики M1–M8 для отчёта.

## Стадия 3 — Тесты
- Новые: ProgressiveLadderTest, NetPlusExitTest, DynamicLadderCapTest, AdaptiveStepTest, MigrationTest (≥25 тестов).
- Конфликтующие старые (скретч R41/R42, кап R43/R52, TP-лестница) — переписать с обоснованием в CHANGELOG.
- Полный прогон :app:testDebugUnitTest (ритуал: kill java, LANG=C.UTF-8, JAVA_HOME, nohup, poll).

## Стадия 4 — UI/менеджер
- Карточка бота: ноги L a/N_A / S b/N_B, бюджет %, класс, k/ρ/λ, покрытие D_N %, net-plus пол; шапка «Результативность»: комиссии/брутто %, средний нетто.
- Проверить обращения менеджера/UI к maxPosPerSide/счётчикам.

## Стадия 5 — Релизный ритуал
- versionCode 95 / versionName "4.48.0"; CHANGELOG prepend (RU); assembleRelease (фон + poll); cert SHA-256 c36825fa…06abe14 сверка; git re-init + tag v4.48.0 + русскоязычный .patch; отчёт .docx (md2docx, fresh inode); KIMI_REF.
