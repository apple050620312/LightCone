# Features

<kbd><b>English</b></kbd> [<kbd>繁體中文</kbd>](features.zh-TW.md)

This page lists what is finished and usable today. For the differences from Paper, see [design, section 11](design.md#11-differences-from-paper). For plugin test results, see [Plugin compatibility](compatibility.md).

## Regions and multiple cores

- Regions run on three quarters of the available processors by default.
- Regions are smaller than in Folia: only fully loaded chunks affect the size of a region. At view distance 7, two players run separately when they are more than about 25 chunks apart. With this feature turned off, it takes about 91.
- Inside one region, several threads work out which players can see which entities. The order of events and the packets sent stay the same.
- When many mobs are close together, repeated sensing, target search and block search are skipped, and idle threads compute some of the paths in advance. In a test with a flat world and one player, each tick took about 30% less time with 2,000 mobs. Mobs behave the same, with [one exception](design.md#62-large-numbers-of-mobs).
- Fast-moving entities such as projectiles and falling blocks can cross region borders. Folia stops them at the border.
- Player input and work handed to a region are processed as soon as they arrive instead of waiting for the next tick. In a test with 8 players, the average wait for player input dropped from 27 ms to 0.14 ms, and teleporting to a distant place that had been visited before went from 209 ms to 46 ms.
- The regions spread their ticks over time instead of competing for the processor every 50 ms. In a test with 60 players spread across the world, CPU usage dropped from 2.26 to 1.90 cores.
- Merging and splitting regions does not disturb the order or timing of contraptions. All [190 vanilla mechanics tests](../compat/mechanics/README.md) pass. Both can be turned off per world with `keep-tick-order` and `keep-periodic-timing`.

## Vanilla features

- Vanilla commands, command blocks and data pack functions that Folia disables work again, for example `scoreboard`, `team`, `data`, `function` and `schedule`. Friendly fire, collision and glow colour follow the team settings. The commands depend on `commands.extra-commands`, and the team settings on `scoreboards.team-effects`.
- The end credits, the bonus chest and pausing an empty server, which Folia disables, work again.
- Wandering traders, patrols and phantoms are calculated once for the whole world, so players who spread out do not cause more of them to spawn.
- The mob cap of each player counts mobs within 128 blocks, the same range as in vanilla. Folia only counts those within the simulation distance, so with a short simulation distance there are more mobs than the cap allows.

## Plugins

- Paper plugins that do not declare Folia support can be loaded too. They take turns: only one plugin's code runs at a time, and when it reads or changes another region, the other regions stop first.
- Respawn, world change, teleport and portal events, which Folia does not fire, are fired again. So are the synchronous login, spawn location and chat events. Plugins can cancel or change them.
- Plugins can use the scoreboard API, and the locator bar shows players in other regions.
- Plugins can add advancements while the server is running, and the progress of online players does not go backwards.
- When a plugin adds many recipes at once, they are indexed only once and the server does not stop. In a test, adding 1,000 recipes went from 1.5 seconds to 0.02 seconds.
- Plugins can create, load and unload worlds while the server is running, for example multi-world, skyblock and minigame plugins. A plugin that declares support for region threads can create worlds during startup, from the global scheduler and from its own region, for example in a player command or an event. On a server that came from CanvasMC only the first two work, as before (`plugins.borrow-regions`).
- [CanvasMC's plugin API](compatibility.md#canvasmcs-plugin-api) is provided: events for teleports, portals, respawns and saving, changing the tick rate of a single region, and unloading worlds asynchronously.
- When you come from CanvasMC, behaviour that differs from it is off by default, such as smaller regions, the events that Folia does not fire, command blocks and data pack functions. See [Compatibility](compatibility.md#coming-from-canvasmc).

## Memory

- Advancements, recipes and chunk data take less memory than in Folia. In a test with 200 players online, the memory still in use after a full garbage collection dropped from 498 MB to 313 MB.
- The items in chests, barrels and shulker boxes are decoded only when something uses them, which cut 6,144 containers full of enchanted gear, books and shulker boxes from 630 MB to 125 MB.
- `/lightcone offline` lists players who left but are still held in memory.

## Saving, and when something fails

- When terrain, entities, data shared by the whole world or player data cannot be read, the file on disk is not overwritten with empty content. If a file is damaged so badly that it has to be rewritten, the whole file is backed up first.
- A player whose data cannot be read is refused instead of joining as a new player.
- If saving or disconnecting one player fails, the error is logged and the server keeps running. Controlled by `crash-protection.finish-disconnects`.
- On shutdown, players are saved before chunks, and every core compresses chunks. With 200 players spread out, this takes about 14 seconds on 8 processors, down from about 40.
- Data shared by the whole world, such as scoreboards, weather and raids, is saved at the autosave interval.

## Monitoring and connections

- `/lightcone` shows the TPS of the whole server and the TPS each player actually gets. `/lightcone plugins` shows how long each queued plugin ran and how long it made others wait. The output is in Chinese only for now.
- Older clients can join through ViaVersion, ViaBackwards and ViaRewind. [Plugin compatibility](compatibility.md#older-clients) lists the versions we tested.

## Configuration

The configuration file is `config/lightcone.yml`. Every setting is described in [Configuration](configuration.md). Most of them turn off one behavior that differs from Folia, and the ones that affect gameplay can be set per world.

`regions.compact`, `parallel.entity-tracker` and `handoff.enabled` turn off smaller regions, parallel tracking and cross-region movement. `regions.buffer-sections` sets the buffer between regions, the five settings under `entities` and `parallel.pathfinding` turn off the changes to mob computation, and the seven settings under `memory` turn off the memory savings one by one. With `plugins.allow-unsupported` turned off, only plugins that declare support are loaded. `plugins.queued` forces the listed plugins to queue. With `worlds.runtime-changes` turned off, worlds cannot be created or unloaded at runtime, as on Folia.
