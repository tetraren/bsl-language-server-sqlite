# Changelog

Основные изменения форка `bsl-language-server-sqlite` относительно базового `1c-syntax/bsl-language-server` (`v1.1.0-rc.9`).

## [0.2.31] - 2026-12-08
- Исправлены 4 причины сбоев `type_info` на типах регистров (`РегистрСведений*`, `РегистрНакопления*`, `РегистрБухгалтерии*`, `РегистрРасчета*` и их английские алиасы): `RecorderIndex` переведён на live `Supplier<ReferenceDatabase>`, добавлены generic-типы регистров в `builtin-platform-types.json`, английские алиасы и резолв голого префикса в `TypeRegistry`/`TypeService`, типизированные реквизиты/измерения/ресурсы в `RegisterTypesRegistrar`, а также безопасный проброс `Type is not found:` / `Global member is not found:` в управляемом MCP.
- Добавлена поддержка репозитория справки платформы 1С (`.hbk`): параметр `platformHelpPath` и capability `"platform-help"` в `/_hub/v1`, JVM-кэш `PlatformContexts` по SHA-256 `.hbk` в `PlatformContextProviderFactory` с очисткой временного каталога `bsl-context-*` и сохранением обратной совместимости (автопоиск установленной 1С при отсутствии репозитория справки -> встроенный JSON fallback).

## [0.2.30] - 2026-12-04
- Репозиторий и артефакт переименованы в `bsl-language-server-sqlite` / `bslls-sqlite.jar`.
- Добавлены обновленный `README.md`, запись в `AUTHORS.md` и релизный `CHANGELOG.md`.

## [0.2.29] - 2026-12-03
- Серверный режим получил `fast-restore` + `expectedSnapshot`, in-place ACID WAL дельты без копирования SQLite и без двойного `PRAGMA quick_check`, O(1) отсечение неподключенных не-BSL файлов.
- При освобождении рабочей области (`completeRelease`) добавлен возврат памяти кучи до перехода в статус `absent`.

## [0.2.28] - 2026-12-03
- Явные CLI-флаги `--hub-external-roots`, `--hub-workspace-root`, `--hub-cache-root`, `--hub-control-token-file` без зависимости от `BSL_HUB_*` env.
- Ускорение холодной индексации ERP (единый `Lease` обхода, параллельное хэширование релевантных файлов, пропуск `OScriptLibraryScanner` без `.os`, `PRAGMA journal_mode=OFF` при заливке с возвратом `WAL` перед публикацией).
- Полноценная O(1) in-place WAL-дельта (`add`/`modify`/`delete`), lock-free трекер прогресса `IndexBuildProgress`, исправлено чтение управляемых форм CF (`Form.xml`).

## [0.2.26] - 2026-12-02
- Оптимизация памяти и холодного старта ERP: ленивая загрузка `FormData` (bounded Caffeine), пропуск `XDTOPackage`, замена неограниченных интернеров, ленивая регистрация форм в `TypeRegistry`, work-stealing планировщик, пакетная запись SQLite по 500 документов.

## [0.2.2] - [0.2.25]
- Реализован персистентный SQLite-кэш индексов (формат 8) с каталогом метаданных, ссылками, `call_hierarchy`, `type_info`, `symbol_text`, `global_member_info`, `.verified`-маркерами и управляемым MCP API `/_hub/v1` для `BSLHub`.
