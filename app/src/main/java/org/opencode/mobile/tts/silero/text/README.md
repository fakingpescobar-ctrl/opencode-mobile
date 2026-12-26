# Silero preprocessor (ported from ruvoice-tts)

This package is a port of the text-preprocessing sources from
[ruvoice-tts](https://github.com/kost-t-human/ruvoice-tts)
(`app/src/main/java/ru/kost/ruvoice/text/`, `SileroData.kt`, `Symbols.kt`,
`bin/StressBin.kt`).

- Copyright (c) kost-t-human
- License: **CC BY-NC-SA 4.0** (non-commercial use only)
- Changes from upstream: package renamed to `org.opencode.mobile.tts.silero.text`;
  preprocessor data files (`stress.bin`, `morph.bin`, `hard_e.txt`,
  `emoji_ru.tsv`, `symbols_ru.tsv`, `accentor.ptl`, `homo.ptl`) are loaded from
  the app's private storage (`SileroTextAssets`) instead of APK assets.

The rest of the app (`org.opencode.mobile.*`) is separate code and is not
covered by this license.
