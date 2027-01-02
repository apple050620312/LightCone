# LightCone

<kbd><b>English</b></kbd> [<kbd>繁體中文</kbd>](README.zh-TW.md)

A multi-core Minecraft server. It is a fork of [Folia](https://github.com/PaperMC/Folia) 26.3, with all changes kept as patches. The goal is to spread the load of a single server across every CPU core, to limit how much a busy region affects other players, and to run ordinary Paper plugins without changes.

> **Where the ideas come from:** most of the core ideas, including the light cone in the name, come from **廢土貓大 (LogoCat)**, the author of Endrod. This is an unofficial, independent reimplementation based on their public videos and posts. See [Credits](#credits), and [how LightCone compares with Endrod](docs/comparison.md) today.

LightCone is still in development. **Do not use it in production, and do not test it with save files you care about.**

## Performance

The TPS players get, out of 20. Higher is better:

| Scenario | Paper | Folia | Canvas | LightCone |
| --- | ---: | ---: | ---: | ---: |
| 200 players spread out, 128 chunks apart | 0.6 | 19.8 | 19.8 | 19.9 |
| 60 players spread out, 128 chunks apart | 9.2 | 20.0 | 20.0 | 20.0 |
| 60 players spread out, 64 chunks apart | 9.1 | 9.3 | 10.0 | **20.0** |
| 60 players spread out, plus 5 common plugins | 9.0 | refused | refused | **20.0** |
| 60 players in one place | 20.0 | 20.0 | 20.0 | 20.0 |
| 5,000 mobs within 9×9 chunks, players in the middle | 11.4 | 10.9 | 13.6 | **17.7** |
| 5,000 mobs within 9×9 chunks, players far away | 11.4 | 20.0 | 20.0 | 20.0 |
| 48 players, plus 41 plugins, many of them demanding | 4.5 | refused | refused | **17.1** |

Other numbers. Lower is better:

| Item | Paper | Folia | Canvas | LightCone |
| --- | ---: | ---: | ---: | ---: |
| 48 players plus 41 plugins, longest stall of the whole server | 11.5 s | refused | refused | **0.3 s** |
| The region with 5,000 mobs, time per tick | 86.7 ms | 91.0 ms | 73.2 ms | **55.8 ms** |
| 2,000 mobs plus redstone and hoppers, time per tick | 29.6 ms | 31.0 ms | 24.1 ms | **18.9 ms** |
| 200 players spread out, memory after a full garbage collection | 9,504 MB | 9,599 MB | 9,894 MB | 8,256 MB |
| 200 players spread out, CPU cores used | 1.3 | 8.7 | 8.2 | 7.8 |

- Measured on 2026-12-27, one server at a time on the same Ryzen 9 7950X. Every cell is the mean of 5 runs, with LightCone at version `16a47db`. Bold means at least 20% better than the runner-up. Times per tick are medians.
- With players spread out, LightCone uses slightly less CPU than Canvas for both 60 and 200 players (4% and 5%), and less than Folia (22% and 10%).
- **Where LightCone is behind today:** with mobs in one place, it uses more CPU than Canvas. That is 18% more with 5,000 mobs, although that region runs 30% more ticks per second, which is about 9% less CPU per tick, and 3% more with 2,000 mobs plus redstone and hoppers.
- The two rows with 41 plugins were measured separately on 2026-12-31, with version `55670ee`: 4 runs on two machines, 5 minutes each, reported as medians. Nobody was disconnected on either server.
- **LightCone is also behind right after all players join a server with that many plugins:** before those measurements started, its longest stall was 1.8 to 4.0 seconds in each run, and Paper's was 0.6 to 5.2 seconds. LightCone's was the longer one in 3 of the 4 runs.
- "Refused": among the common plugins, Folia and Canvas do not load Vault and EssentialsX. Of the 41 plugins, they only enable WorldEdit.
- With 200 players spread out, Paper uses little CPU because it runs at only 0.6 TPS and gets far less done.

[Benchmarks](docs/benchmarks.md) describes every scenario and lists the full data and conditions.

## Goals

| Goal | How we check it | Today |
| --- | --- | --- |
| Use every core | 200 players spread out keep 20 TPS | 19.9, Paper gets 0.6 |
| A busy region does not slow down the others | With 5,000 mobs in one place, players far away keep 20 TPS | 20.0, Paper gets 11.4 |
| Ordinary Paper plugins just work | Public plugins run the same actions and give the same results as on Paper | 445 of 475 give exactly the same results |
| Support six kinds of plugins | Plugins for Bukkit and Paper, adapted to or written for Folia, and adapted to or written for CanvasMC all load and work | All six kinds load and run, and CanvasMC's own plugin API is provided. We tried out 56 plugins written for Folia. [Status of each kind](docs/compatibility.md#six-kinds-of-plugins) |
| Keep up with Paper under many heavy plugins | With the same plugins, TPS is not lower than Paper's and stalls are not longer | 17.1 TPS, Paper gets 4.5. The longest stall is 0.3 s, Paper's is 11.5 s. Right after everyone joins, it still stalls longer than Paper in most runs |
| Vanilla mechanics stay the same | The mechanics tests give the same results as Paper | All 190 pass |
| Use less memory than Folia | Less memory in use after a full garbage collection with the same 200 players | 8,256 MB, Folia uses 9,599 MB |
| Every change can be turned off | Each one has a setting that goes back to Folia's behaviour | In progress. The ones without a switch are listed in [design, section 12](docs/design.md#12-changes-without-a-switch) |
| Run for a long time | Several days without a crash | Not there yet. The longest run so far was 24 hours, without a crash or damaged saves ([numbers and limits](docs/benchmarks.md#running-for-24-hours)) |

The defaults behave like vanilla with every optimisation turned on. The [development plan](docs/plan.md) lists the order of work.

## Plugin compatibility

| Test | Result |
| --- | --- |
| Basic actions with 497 public plugins | Of the 475 we could compare, 445 match Paper exactly, 26 differ for reasons unrelated to compatibility, and 4 kick the test players and were not really tested |
| 174 plugins that affect gameplay, running commands and clicking menus automatically | No crashes. 168 gave complete results, and 125 of them match Paper exactly. It has found 3 problems on our side so far, and all are fixed |
| 14 large gameplay plugins, used the way real players would | The only differences from Paper are random results, ordering and one extra message |
| 5 simulated older clients, from 1.8 to 1.21.4 | Logging in, breaking blocks, chests, fighting, teleporting and respawning match Paper |

Most features of these plugins have not been tested. [Plugin compatibility](docs/compatibility.md) has the details and the known problems.

## Features

- Regions are smaller than in Folia: at view distance 7, two players run separately when they are about 25 chunks apart. With this feature turned off, it takes about 91.
- Plugins that do not declare Folia support can be loaded, and they can create, load and unload worlds while the server is running.
- Commands, command blocks, data pack functions, scoreboards and many events that Folia disables work again.
- Fast-moving entities such as arrows and falling blocks can cross region borders.
- When a save file cannot be read, it is not overwritten with empty content.
- `/lightcone` shows the TPS each player actually gets, and `/lightcone plugins` shows how long each plugin made others wait.

See [Features](docs/features.md) for the full list.

## Building

```sh
./gradlew applyAllPatches
./gradlew createPaperclipJar
```

You need Git and JDK 21 or later. The server jar ends up in `lightcone-server/build/libs/`. [Building](docs/building.md) covers the setup on Windows, version numbers and folders. Before you start the server for the first time, you need to read and accept the [Minecraft EULA](https://aka.ms/MinecraftEULA) yourself.

## Documentation

| Document | Contents |
| --- | --- |
| [Benchmarks](docs/benchmarks.md) | Full data, conditions and metrics for every scenario |
| [Plugin compatibility](docs/compatibility.md) | Which plugins were tested, what differs, and known problems |
| [Features](docs/features.md) | Everything that is finished |
| [Configuration](docs/configuration.md) | Every setting in `config/lightcone.yml` |
| [Design](docs/design.md) | How regions, plugins and mob computation work, and the differences from Paper |
| [Comparison with Endrod](docs/comparison.md) | What is done and what is not |
| [Development plan](docs/plan.md) | The phases, and when each one counts as finished |
| [Building](docs/building.md) | Setup, compiling and folders |
| [Credits](docs/credits.md) | The source of each idea, links to the videos and posts, and references |
| [Vanilla mechanics tests](compat/mechanics/README.md) | How contraptions are compared with Paper tick by tick |
| [Plugin API tests](compat/plugin-api/README.md) | How the API is compared with Paper call by call |

## Credits

**Ideas: 廢土貓大 (LogoCat).** They built Endrod for 廢土, a Minecraft server in Taiwan. These ideas come from the [videos](https://www.youtube.com/@LogoCat) and posts they published:

- Add a layer on top of Folia so that unmodified Paper plugins can run.
- The "spacetime light cone" (時空光錐): keep the area each player affects as small as possible, so that regions separate early.
- Split the work inside one region across several cores, and gather the results in order at the end.
- TPS metrics based on what players actually experience.

Our approach is not always the same as theirs. The credits page also lists what we changed after testing. As far as we know, the code of Endrod has not been published. This repository contains none of it, and it is not affiliated with or endorsed by 廢土貓大 or the 廢土 server. Any mistakes here are ours.

We also asked LogoCat. They said that giving the videos to an AI as a prompt can "of course" produce it, and warned us about responsibility, demand and how hard it is to run plugins in parallel. See [what they told us](docs/credits.md#what-they-told-us).

**Code:** built on Folia, Paper and their upstream projects.

## License

The server code keeps Folia's [GPL-3.0](LICENSE). Files from Paper and Folia keep their original copyright notices.

This is not an official Minecraft product. It is not approved by or associated with Mojang or Microsoft.
