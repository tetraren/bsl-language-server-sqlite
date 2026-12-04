# bsl-language-server-sqlite (`bslls-sqlite.jar`)

Форк [1c-syntax/bsl-language-server](https://github.com/1c-syntax/bsl-language-server) с персистентным SQLite-кэшем индексов, инкрементальными O(1) WAL-дельтами и управляемым MCP-сервером для ИИ-агентов.

[![Java 21+](https://img.shields.io/badge/Java-21%2B%20(Semeru%20OpenJ9%20%2F%20HotSpot)-059669)](#требования)
[![License: LGPL-3.0](https://img.shields.io/badge/License-GNU%20LGPL%20v3.0-blue)](COPYING.md)

Нужен готовый комплект "скачал и работает" (Windows All-in-One с встроенной Java или Docker-стек с OAuth)? Смотрите главный репозиторий **[1c-bsl-mcp-suite](https://github.com/tetraren/1c-bsl-mcp-suite)**.

---

## Ключевые особенности

- **Персистентный SQLite-кэш (формат 8)** - индекс ссылок, символов и типов сохраняется в единой базе SQLite. Восстановление полной конфигурации 1С:ERP (~25 800 модулей) в режиме `fast-restore` занимает **~0.5-1.0 с** без повторного парсинга и обхода дерева.
- **O(1) инкрементальные WAL-дельты** - изменение, добавление или удаление `.bsl` (а также неподключенных `.xml`/`.mdo`/`.form`) применяется in-place за **0.3-1.0 с** без копирования 2.3 ГБ файла БД.
- **Управляемый MCP-сервер** - поддерживает `stdio`, `sse` и `streamable` HTTP, 12-14 MCP-инструментов (символы, определения, ссылки, иерархия вызовов, вывод типов, текст методов) и внутренний управляющий API `/_hub/v1` с трекером прогресса.
- **Экономичная работа по памяти** - оптимизировано под Eclipse Semeru 25 (OpenJ9) и OpenJDK 25: на полной ERP в простое держит ~300-450 МБ RSS.

---

## Быстрый старт (самостоятельный запуск, без BSLHub)

**Вариант 1: MCP по Streamable HTTP (подключение агента по URL):**

```bash
java --enable-native-access=ALL-UNNAMED \
  -Xms128m -Xmx4g \
  -Dfile.encoding=UTF-8 \
  -Dapp.cache.fullPath=./bsl-cache \
  -Dapp.telemetry.enabled=false \
  -jar bslls-sqlite.jar mcp --protocol streamable --persistent-cache --server.port=8080
```

Что делает этот запуск: поднимает автономный MCP-сервер на `http://127.0.0.1:8080/mcp` с персистентным SQLite-кэшем в папке `./bsl-cache`, кодировкой UTF-8 и отключенной телеметрией. ИИ-агент подключается напрямую по URL и открывает проект инструментом `register_workspace_folder`; при повторном запуске индекс читается из SQLite без повторного разбора.

**Вариант 2: MCP по STDIO (режим по умолчанию для локальных агентов):**

```bash
java --enable-native-access=ALL-UNNAMED \
  -Xmx4g -Dfile.encoding=UTF-8 \
  -Dapp.cache.fullPath=./bsl-cache \
  -Dapp.telemetry.enabled=false \
  -jar bslls-sqlite.jar mcp --persistent-cache
```

Что делает этот запуск: запускает MCP-сервер в режиме по умолчанию (`stdio`) - обмен идет через stdin/stdout, процесс завершается при закрытии клиента. Если заменить `mcp --persistent-cache` на `lsp` (или убрать аргументы), запустится стандартный LSP-сервер для IDE.

*(При запуске на Eclipse Semeru / OpenJ9 можно добавить `-XX:+IdleTuningGcOnIdle -Xshareclasses:name=bslls-sqlite,nonfatal` для быстрого старта и возврата памяти ОС в простое; для нативного SCC рекомендуется предварительно распаковать `bootJar` командой `java -Djarmode=tools -jar bslls-sqlite.jar extract`.)*

---

## Справка по ключам командной строки

Подкоманды CLI: `lsp` (по умолчанию), `mcp`, `analyze`, `format`, `websocket`, `version`.

Основные флаги подкоманды `mcp`:

| Флаг | Описание |
|---|---|
| `-c`, `--configuration <path>` | Путь к файлу конфигурации `.bsl-language-server.json` |
| `--protocol <stdio\|sse\|streamable>` | Транспорт MCP (по умолчанию `stdio`) |
| `--persistent-cache` | Включить персистентный SQLite-кэш индексов |
| `--cache-revision <id>` | Идентификатор ревизии/снимка кэша |
| `--hub-managed` | Включить управляемый режим для `BSLHub` (`/_hub/v1`) |
| `--hub-external-roots` | Разрешить индексацию произвольных локальных папок в `--hub-managed` |
| `--hub-workspace-root <path>` | Корневой каталог рабочих деревьев |
| `--hub-cache-root <path>` | Корневой каталог SQLite-кэша |
| `--hub-control-token-file <path>` | Путь к файлу токена управляющего API |
| `--server.port=<port>` | HTTP-порт для `sse` / `streamable` (`0` - случайный порт) |

Полезные системные свойства JVM: `-Dapp.cache.fullPath=<dir>`, `-Dorg.sqlite.tmpdir=<dir>` (каталог с правом `exec` для JNI `sqlite-jdbc`), `-Dapp.telemetry.enabled=false`.

---

## Требования и сборка

- **Запуск:** Java 21+ (рекомендуется Java 25: Eclipse Semeru Open Edition / OpenJ9 или Eclipse Temurin).
- **Сборка:** JDK 21+ (Gradle Wrapper включен в репозиторий).

```bash
# Сборка исполняемого bootJar
./gradlew bootJar

# Полная сборка и тесты
./gradlew build
```

Готовый исполняемый архив создается в `build/libs/*-exec.jar`. Docker-образы и скрипты поставки комплекта находятся в [1c-bsl-mcp-suite](https://github.com/tetraren/1c-bsl-mcp-suite).

---

## Благодарности и лицензия

- Огромная благодарность команде **[1c-syntax/bsl-language-server](https://github.com/1c-syntax/bsl-language-server)** и авторам `bsl-parser`, `mdclasses`, `bsl-common-library`, `bsl-context` за фундамент проекта.
- Распространяется под лицензией **GNU Lesser General Public License v3.0 (LGPL-3.0-or-later)** - см. [COPYING.md](COPYING.md).
