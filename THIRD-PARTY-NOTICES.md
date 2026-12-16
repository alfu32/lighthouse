# Third-party notices

Lighthouse bundles the following third-party material in addition to the libraries listed in the build files
(each library keeps its own licence file inside the jars).

## JetBrains Mono

The default code font of the desktop app (editor, text areas, popups) is JetBrains Mono, packaged through
`com.formdev:flatlaf-fonts-jetbrains-mono`.

    Copyright 2020 The JetBrains Mono Project Authors (https://github.com/JetBrains/JetBrainsMono)

It is licensed under the SIL Open Font License, Version 1.1 (https://openfontlicense.org). The full licence text is bundled in the
fat jars as `com/formdev/flatlaf/fonts/jetbrains_mono/OFL.txt`. The font is not sold on its own and its name is not changed.

## JSVG

The response body Image viewer renders SVG with `com.github.weisj:jsvg` 2.2.0 (https://github.com/weisj/jsvg), always with external
resources denied (no files, no network, no scripts).

    Copyright (c) 2021-2025 Jannis Weis

It is licensed under the MIT License; the licence text ships inside the jar (`META-INF`) and in the fat jars.
