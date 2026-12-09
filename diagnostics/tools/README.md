# tools — вспомогательные скрипты диагностики

| Файл | Что делает |
|---|---|
| `wav16k.mjs` | любой PCM16 WAV → 16 кГц mono PCM16 (в таком виде его ждёт GigaAM в `../stt/`) |
| `push-bin.mjs` | заливает бинарники в `main` через GitHub API одним коммитом (base64-блоб) |
| `delete-repo-files.mjs` | удаляет файлы из `main` через Contents API (нужен `sha` каждого) |
| `restore-blob.mjs` | достаёт удалённый файл обратно из истории по blob-sha (аргументы: `<sha> <путь>`) |

Все три — через bun из установленного APK:

```sh
NATIVE=$(dirname "$(pm path org.opencode.mobile.debug | sed 's/package://' | head -1)")/lib/arm64
APPF=/data/user/0/org.opencode.mobile.debug/files
LD_LIBRARY_PATH="$APPF/musl:$NATIVE" "$NATIVE/libldmusl.so" "$NATIVE/libbun-musl.so" \
  diagnostics/tools/wav16k.mjs вх.wav вых.wav
```

`push-bin.mjs` и `delete-repo-files.mjs` читают токен из
`/data/user/0/org.opencode.mobile.debug/files/.ghtoken` — он живёт только на телефоне и
в репозиторий не попадает. Аргументы:

```sh
# залить: <сообщение коммита> <локальный> <путь в репо> [...]
push-bin.mjs "stt: новый WAV" diagnostics/stt/wav/x_16k.wav diagnostics/stt/wav/x_16k.wav

# удалить: <сообщение коммита> <путь в репо> [...]
delete-repo-files.mjs "diagnostics: убрать устаревший WAV" diagnostics/stt/wav/x_16k.wav
```

Почему отдельный пушер для бинарников: текстовый пушер (`opencode-cache/opencode/_push-files.sh`)
прогоняет файл через `sed`/`awk`, чтобы получить JSON-строку, и на WAV ломается на первом
же `"` или невалидном UTF-8. Здесь содержимое кодируется в base64 целиком.
