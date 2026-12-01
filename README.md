# u-context-example-rag

RAG-сервис для поиска и хранения документации по тестированию REST API. Codex и Claude Code подключаются к одной базе знаний через MCP. Сервис возвращает фрагменты с источниками, которые агент может цитировать в ответе.

## Локальный запуск

Понадобятся JDK 24, Docker с Compose, Python 3 и локальный [Ollama](https://ollama.com/download). Gradle устанавливается через Wrapper.

1. Поднимите PostgreSQL с расширением pgvector.

   ```sh
   docker compose up -d --wait postgres
   ```

2. Запустите Ollama. Если он уже работает как локальное приложение или служба, сразу загрузите модель.

   ```sh
   ollama serve
   ```

   Для загрузки модели используйте отдельный терминал.

   ```sh
   ollama pull bge-m3:latest
   ```

3. Установите токен и запустите сервис. Для запуска клиентов используйте то же значение токена. Например, запустите сервис и клиенты из терминалов с одной и той же переменной окружения.

   ```sh
   export RAG_MCP_TOKEN="$(openssl rand -hex 32)"
   ./gradlew bootRun
   ```

MCP доступен по адресу `http://127.0.0.1:8080/mcp`. При старте Flyway применяет миграции. Если меняете пароль Docker-базы, задайте `RAG_DATABASE_PASSWORD` до первого запуска Compose и используйте то же значение для приложения. Для нестандартного порта Docker-базы обновите и `RAG_DATABASE_PORT`, и `RAG_DATABASE_URL`.

| Переменная | Значение по умолчанию |
|---|---|
| `RAG_MCP_TOKEN` | Обязательна. Bearer-токен для всех запросов к MCP |
| `RAG_PORT` | `8080` |
| `RAG_DATABASE_URL` | `jdbc:postgresql://localhost:5432/rag` |
| `RAG_DATABASE_USER` | `rag` |
| `RAG_DATABASE_PASSWORD` | `rag-local-dev` |
| `RAG_OLLAMA_URL` | `http://127.0.0.1:11434` |
| `RAG_OLLAMA_MODEL` | `bge-m3:latest`, 1024 измерения |

## Подключение агентов

Запускайте оба клиента с заданной переменной `RAG_MCP_TOKEN`. Если меняете `RAG_PORT`, укажите его и в URL клиента.

В Codex зарегистрируйте сервер командой `codex mcp add`.

```sh
codex mcp add rest-api-rag --url http://127.0.0.1:8080/mcp --bearer-token-env-var RAG_MCP_TOKEN
codex mcp list
```

Для Claude Code добавьте этот сервер в `.mcp.json` проекта. Если файл уже есть, добавьте запись к существующим `mcpServers`.

```json
{
  "mcpServers": {
    "rest-api-rag": {
      "type": "http",
      "url": "http://127.0.0.1:8080/mcp",
      "headers": {
        "Authorization": "Bearer ${RAG_MCP_TOKEN}"
      }
    }
  }
}
```

При первом открытии проекта подтвердите подключение в Claude Code и проверьте его командой `/mcp`. Загружайте записи через `create_document`. Параметры и результаты операций описаны в [контракте MCP](docs/mcp-tools.md).

## Разработка

- [Правила для агентов](AGENTS.md)
- [Архитектура](docs/architecture.md)
- [Тестирование](docs/testing.md)

Редактируйте исходники документации, правил и скиллов в `project/`. Для публикации копий в репозитории запустите `python3 scripts/sync_project_files.py`.
