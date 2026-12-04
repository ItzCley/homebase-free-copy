# Homebase Recreation (Fabric 1.21.11)

Server-side Fabric mod (vanilla clients can join) plus an owner-only admin client mod.

- `common/`: shared packets and protocol version
- `server/`: config, owner auth, admin channel (gameplay lands here stage by stage)
- `client/`: owner-only GUI (not needed by players)

Progress and the full feature list: [docs/FEATURES.md](docs/FEATURES.md).

## Build
Java 21 and Gradle 8.14+: `gradle build`. Jars: `server/build/libs`, `client/build/libs`.
CI builds on every push (`.github/workflows/build.yml`).

> **Verify versions first.** `gradle.properties` (Yarn mappings, Loader, Fabric API, Loom) was written
> without network access. Confirm them at https://fabricmc.net/develop for Minecraft 1.21.11.

## Setup
1. Put the server jar in `mods/` with Fabric API.
2. In the server **console**: `homebase owner add <your-name>` (player must be online). Players cannot run this.
3. Put the client jar in your own client's `mods/`. Others need nothing.

Config: `config/homebase/config.json`. No credentials are stored or committed.
