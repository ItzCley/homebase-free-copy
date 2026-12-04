# Homebase Recreation (Fabric 1.21.11)

One mod, one jar. Works in singleplayer, on a LAN world and on a dedicated server.
- Singleplayer / LAN: you are the owner automatically. Press **Right Shift** to open the GUI.
- Dedicated server: run `homebase owner add <name>` in the server console (player online).
  Other players do not need the mod.

Build: `gradle build` (Java 21). Jar: `build/libs/homebase-*.jar` (not the `-sources` one).
Versions in `gradle.properties` must be verified at https://fabricmc.net/develop.
Checklist: docs/FEATURES.md. Config: `config/homebase/config.json`.
