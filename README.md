# Homebase Recreation (Fabric 1.21.11)

One mod, one jar. Works in singleplayer, on a LAN world and on a dedicated server.
- Singleplayer / LAN: you are the owner automatically. Press **Right Shift** for the GUI.
- Dedicated server: run `homebase owner add <name>` in the server console. Other players need nothing.

## Commands (owner or console)
| Command | Effect |
|---|---|
| `/homebase give <nuke\|stab\|wither\|null_pearl_cannon\|railgun\|grapple\|all> [player]` | Gives the custom fishing rod(s). Strike rods are reusable, no cooldown |
| `/homebase strike <nuke\|stab\|wither> [x y z]` | Instant strike at you or at coordinates |
| `/homebase give <ward_sword\|phantom_daggers\|wild_sword\|beam_bow\|heart\|null_horn>` | Strength SMP / Null Horn items (`give all` gives everything) |
| `/homebase strength set <player> <0-5>` | Set a player's Strength level |
| `/homebase tp farlands` | Teleport to the original Far Lands coordinates (x=12,550,821) |
| `/bot spawn <fighter\|hard\|mace\|naked\|normal\|null\|redstoner\|slayer\|spear\|stacked>` | Spawns a bot |
| `/bot follow\|attack\|shield\|jump\|walk\|run\|stop` | Orders all bots |
| `/bot slayer attack` | Slayers go after everyone except their owner |
| `/bot clear` | Removes all bots |
| `/homebase owner add\|remove <player>` | Console only |

## Rods (Unstable SMP style)
Click once to cast, click again to reel in. Strike rods are reusable, no cooldown and the strike lands ~0.5s later at the hook.
Nuke = the Orbital TNT Cannon pattern: 12 concentric, slightly twisted rings of TNT (about 500) dropped from 28 blocks up, all on the same tick so they detonate together. Stab = TNT column down to bedrock. Wither = wither skulls rain down.
Grappling hook = reel in to be pulled to where the hook landed. Rods work while "Unstable SMP" is on in the GUI (default on).

Build: `gradle build` (Java 21, Gradle 9.2+). Jar: `build/libs/homebase-*.jar` (not `-sources`).
Checklist: docs/FEATURES.md. Config: `config/homebase/config.json`.

## Strength SMP (toggle "Strength SMP" in the GUI)
Start +1, range +0..+5, each level = +1 attack damage. Killed by a player: -1. Kill a player: +1.
Ward Sword (hang in air, charge 3s, then a sonic beam), Raycast Bow, Phantom Daggers (3 beams), Wild Sword (Speed IX), Heart (+1 permanent heart, max 10).
Ward Sword numbers are editable in the GUI (cooldown, damage, air time, blocks up, beam length, fire).

## Mods to install alongside (Modrinth, server side)
- **Unstable Generation** (Far Lands, Underworld, Great Sea, Mist) or a "Farlands" mod for 1.21.11: world generation is
  not reimplemented here; these mods already do it accurately.

## Server features (Combat / Items / Players / Staff)
Combat log, damage limits, damage multipliers, TNT minecart ban, item limits, AFK protection, `/back`, `/announce`, chat mentions, anti-spam, anti-swear, anti-admin-abuse and anti-ping-spoofing now run server-side when their toggle is on. Discord and Anti VPN need an external webhook / IP-lookup service and are not implemented.

## Bots and The Totem Of Null
- Every bot except the Null is hostile to its owner from the moment it spawns (`/bot follow` or `/bot stop` calms it down). Bots do not fight Nulls.
- The Null never attacks its owner. Armor: netherite with flow trim (netherite), chestplate with flow trim (quartz). The horn's herald wears the same set.
- **The Totem Of Null** (`/homebase give totem_of_null`, Totem of Undying with Curse of Vanishing): while it is in your inventory, your Nulls act like tamed dogs: they follow you on foot and attack whoever hits you or whoever you hit (players and bots), and keep at it until that player is dead. When the totem pops, every Null on the server is sent to the void.
