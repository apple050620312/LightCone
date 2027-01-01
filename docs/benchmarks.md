# Benchmarks

<kbd><b>English</b></kbd> [<kbd>繁體中文</kbd>](benchmarks.zh-TW.md)

These are the results from 2026-12-27. The four servers took turns on the same machine, with 5 runs per cell. The numbers after ± and in square brackets are 95% confidence intervals. LightCone was at version `16a47db`. The runs [with many heavy plugins](#with-many-heavy-plugins) used a later version.

## Key points

- With 200 players spread out, Paper drops to 0.6 TPS, while Folia, Canvas and LightCone all stay above 19.7.
- With players 64 chunks apart, Folia and Canvas merge everyone into one region and reach only 9.3 and 10.0 TPS. LightCone's regions are smaller, stay separate and keep 20.0.
- With 5,000 mobs within 9×9 chunks, the players in the middle get 17.7 TPS on LightCone, 13.6 on Canvas, 11.4 on Paper and 10.9 on Folia.
- With players spread out, LightCone uses the least CPU. With 60 players it uses 4% less than Canvas and 22% less than Folia, and with 200 players 5% and 10% less. Its MSPT P95 is 9% lower than Canvas's with 60 players, with no clear difference at 200. Paper uses even less because its TPS is far lower.
- With mobs in one place, LightCone uses more CPU than Canvas: 18% more with 5,000 mobs, although the region with the mobs runs 30% more ticks per second, which is about 9% less CPU per tick, and 3% more with 2,000 mobs plus machines and the other players 48 chunks away.
- With 48 players and 41 plugins, many of them demanding, LightCone gets 17.1 TPS and Paper 4.5, and the whole server stalls for a much shorter time. See [the numbers below](#with-many-heavy-plugins).

## Conditions

- The date was 2026-12-27. The versions were LightCone `16a47db`, Paper 26.3-276, Folia 26.3-31 and Canvas 26.3-1063.
- The machine was a dedicated Ryzen 9 7950X (32 threads) running Linux. The server got 28 logical processors, and the other 4 were kept for the simulated players and the measuring tools. The server ran at the lowest priority and without internet access.
- There was one run at a time. The machine also hosts other services, so every run records the CPU used by other programs and is discarded and repeated above a threshold. All 130 runs were valid, no server crashed and no player was disconnected. With 60 players 64 chunks apart, Canvas was still not stable at the end of the warm-up in 1 run, which is included.
- Java 25, G1GC, a 24 GB heap, view distance 7 and simulation distance 4. Folia, Canvas and LightCone each used 12 region threads.
- All four servers were started with `--add-modules=jdk.incubator.vector`, because Canvas needs it to turn on its SIMD optimisations.
- All four servers used the same pre-generated worlds and simulated players. Each run warmed up for 60 to 120 seconds and was then measured for 60 seconds.

## Scenarios

| Scenario | What happens |
| --- | --- |
| Players spread out | Every player has their own plot, 128 or 64 chunks apart, and walks along a square with sides of 12 blocks. The terrain is normal vanilla terrain |
| Players in one place | 60 players share one place, and each walks along a square with sides of 4 blocks |
| Common plugins | The same as players spread out, plus Vault, EssentialsX, LuckPerms, WorldEdit and WorldGuard |
| Many mobs | A flat world with 5,000 villagers, iron golems and husks spread evenly over 9×9 chunks, with cramming damage turned off. 4 players in creative mode stand in the middle and another 4 stand 128 chunks away. Nobody moves |
| Mobs plus contraptions | The same as many mobs, but with only 2,000 of them and with redstone clocks and hoppers nearby. Another 8 players stand 48 or 20 chunks away |

Read the 128-chunk and 64-chunk results together. At 64 chunks, Folia and Canvas merge all players into one region. At 128 chunks, they separate them just as LightCone does. Looking only at the 64-chunk cell would wrongly suggest that LightCone is always faster.

## Metrics

| Metric | Definition |
| --- | --- |
| TPS | Player TPS: the TPS of each player's region, added up and divided by the number of players. The maximum is 20 |
| TPS, lowest 5% | The TPS of every player is calculated every 5 seconds, and the lowest 5% are averaged |
| TPS near the load | Only the players standing in the middle of the mobs |
| MSPT | Milliseconds per tick in regions with players, given as the median (P50), the 95th percentile (P95) and the maximum. Scenarios with many mobs count only the region with the mobs. On Paper the whole server is one region, so this is the time the whole server needs for one tick |
| CPU cores | How many logical processors the server used on average |
| Memory | The heap still in use after a full garbage collection at the end of the run |

The tools also calculate the TPS of the worst region and the share of lagging players (players whose region runs below 15 TPS). The full rules are in the [metrics specification](../benchmark/contract/METRICS.md).

## Results

### 60 players spread out, 128 chunks apart

| Server | Runs | Failed | TPS | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 9.2 ± 0.1 | 8.7 ± 0.7 | 106.4 ± 1.2 | 126.4 ± 2.6 | 171 ± 16 | 1.14 ± 0.01 | 3,066 ± 4 |
| Folia | 5 | 0 | 20.0 ± 0.0 | 19.8 ± 0.0 | 1.8 ± 0.0 | 2.8 ± 0.1 | 74 ± 14 | 2.52 ± 0.05 | 3,072 ± 6 |
| Canvas | 5 | 0 | 20.0 ± 0.0 | 19.9 ± 0.1 | 1.4 ± 0.1 | 2.1 ± 0.2 | 59 ± 7 | 2.05 ± 0.08 | 3,152 ± 3 |
| LightCone | 5 | 0 | 20.0 ± 0.0 | 19.9 ± 0.1 | 1.4 ± 0.0 | 1.9 ± 0.0 | 40 ± 27 | 1.96 ± 0.03 | 2,670 ± 4 |

- LightCone compared with Paper: TPS +10.84 ± 0.14 (better); MSPT P95 0.015× [0.015, 0.016] (better); CPU 1.71× [1.68, 1.75]
- LightCone compared with Folia: TPS +0.01 ± 0.01 (no clear difference); MSPT P95 0.70× [0.67, 0.73] (better); CPU 0.78× [0.76, 0.79]
- LightCone compared with Canvas: TPS +0.00 ± 0.01 (no clear difference); MSPT P95 0.91× [0.84, 0.98] (better); CPU 0.96× [0.93, 0.99]

### 60 players spread out, 64 chunks apart

| Server | Runs | Failed | TPS | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 9.1 ± 0.3 | 8.8 ± 0.5 | 107.5 ± 3.4 | 128.0 ± 7.2 | 167 ± 15 | 1.15 ± 0.02 | 3,008 ± 7 |
| Folia | 5 | 0 | 9.3 ± 0.2 | 8.5 ± 0.7 | 104.9 ± 2.5 | 124.2 ± 4.5 | 164 ± 17 | 1.14 ± 0.02 | 2,996 ± 9 |
| Canvas | 5 | 0 | 10.0 ± 0.2 | 9.4 ± 0.6 | 97.8 ± 1.8 | 113.9 ± 4.3 | 151 ± 13 | 1.10 ± 0.01 | 3,073 ± 3 |
| LightCone | 5 | 0 | 20.0 ± 0.0 | 19.8 ± 0.1 | 1.4 ± 0.0 | 1.9 ± 0.0 | 62 ± 23 | 1.97 ± 0.04 | 2,631 ± 4 |

- LightCone compared with Paper: TPS +10.91 ± 0.31 (better); MSPT P95 0.015× [0.014, 0.016] (better); CPU 1.71× [1.67, 1.75]
- LightCone compared with Folia: TPS +10.69 ± 0.24 (better); MSPT P95 0.015× [0.015, 0.016] (better); CPU 1.73× [1.68, 1.78]
- LightCone compared with Canvas: TPS +9.99 ± 0.24 (better); MSPT P95 0.017× [0.016, 0.017] (better); CPU 1.79× [1.75, 1.82]

### 200 players spread out, 128 chunks apart

| Server | Runs | Failed | TPS | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 0.6 ± 0.0 | 0.5 ± 0.1 | 1,623.5 ± 98.0 | 1,933.6 ± 117.1 | 2,025 ± 124 | 1.34 ± 0.02 | 9,504 ± 21 |
| Folia | 5 | 0 | 19.8 ± 0.0 | 19.5 ± 0.1 | 1.9 ± 0.0 | 2.8 ± 0.1 | 95 ± 9 | 8.72 ± 0.32 | 9,599 ± 13 |
| Canvas | 5 | 0 | 19.8 ± 0.0 | 19.7 ± 0.1 | 1.7 ± 0.0 | 2.6 ± 0.1 | 90 ± 8 | 8.25 ± 0.14 | 9,894 ± 4 |
| LightCone | 5 | 0 | 19.9 ± 0.0 | 19.8 ± 0.1 | 1.6 ± 0.0 | 2.5 ± 0.1 | 92 ± 13 | 7.84 ± 0.23 | 8,256 ± 13 |

- LightCone compared with Paper: TPS +19.24 ± 0.04 (better); MSPT P95 0.0013× [0.0012, 0.0014] (better); CPU 5.86× [5.66, 6.07]
- LightCone compared with Folia: TPS +0.09 ± 0.05 (better); MSPT P95 0.90× [0.88, 0.92] (better); CPU 0.90× [0.89, 0.91]
- LightCone compared with Canvas: TPS +0.01 ± 0.02 (no clear difference); MSPT P95 0.96× [0.91, 1.01] (no clear difference); CPU 0.95× [0.91, 0.99]

### 60 players in one place

| Server | Runs | Failed | TPS | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 6.7 ± 0.3 | 10.5 ± 0.3 | 33 ± 30 | 0.73 ± 0.03 | 376 ± 1 |
| Folia | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 7.3 ± 0.3 | 10.1 ± 1.0 | 24 ± 27 | 0.40 ± 0.02 | 373 ± 1 |
| Canvas | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 5.8 ± 0.2 | 9.3 ± 0.5 | 24 ± 30 | 0.47 ± 0.01 | 392 ± 1 |
| LightCone | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 5.1 ± 0.3 | 8.3 ± 0.2 | 48 ± 26 | 0.35 ± 0.02 | 315 ± 1 |

- LightCone compared with Paper: TPS +0.00 ± 0.00 (no clear difference); MSPT P95 0.79× [0.75, 0.83] (better); CPU 0.48× [0.46, 0.51]
- LightCone compared with Folia: TPS +0.00 ± 0.00 (no clear difference); MSPT P95 0.82× [0.75, 0.89] (better); CPU 0.88× [0.85, 0.91]
- LightCone compared with Canvas: TPS +0.00 ± 0.00 (no clear difference); MSPT P95 0.89× [0.83, 0.96] (better); CPU 0.74× [0.72, 0.77]

### 5,000 mobs in one place

| Server | Runs | Failed | TPS | TPS near the load | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 11.4 ± 0.3 | 11.4 ± 0.3 | 11.2 ± 0.3 | 86.7 ± 2.3 | 94.9 ± 4.0 | 153 ± 5 | 1.30 ± 0.01 | 642 ± 1 |
| Folia | 5 | 0 | 15.4 ± 0.1 | 10.9 ± 0.2 | 10.5 ± 0.2 | 91.0 ± 1.8 | 100.5 ± 2.9 | 168 ± 14 | 1.36 ± 0.01 | 640 ± 2 |
| Canvas | 5 | 0 | 16.8 ± 0.2 | 13.6 ± 0.3 | 13.4 ± 0.3 | 73.2 ± 1.6 | 78.8 ± 2.5 | 146 ± 9 | 1.34 ± 0.02 | 635 ± 3 |
| LightCone | 5 | 0 | 18.9 ± 0.1 | 17.7 ± 0.3 | 17.2 ± 0.8 | 55.8 ± 0.5 | 60.1 ± 2.7 | 123 ± 4 | 1.59 ± 0.04 | 556 ± 4 |

- LightCone compared with Paper: TPS near the load +6.30 ± 0.49 (better); MSPT P95 0.63× [0.59, 0.68] (better); CPU 1.23× [1.20, 1.25]
- LightCone compared with Folia: TPS near the load +6.84 ± 0.38 (better); MSPT P95 0.60× [0.56, 0.63] (better); CPU 1.17× [1.14, 1.20]
- LightCone compared with Canvas: TPS near the load +4.13 ± 0.41 (better); MSPT P95 0.76× [0.72, 0.81] (better); CPU 1.18× [1.15, 1.21]

### Five common plugins, 60 players spread out, 128 chunks apart

| Server | Runs | Failed | TPS | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 9.0 ± 0.2 | 8.8 ± 0.2 | 108.4 ± 2.2 | 127.7 ± 1.5 | 164 ± 39 | 1.15 ± 0.03 | 3,126 ± 2 |
| LightCone | 5 | 0 | 20.0 ± 0.0 | 19.8 ± 0.1 | 1.4 ± 0.0 | 2.0 ± 0.0 | 67 ± 30 | 2.03 ± 0.02 | 2,727 ± 5 |

- LightCone compared with Paper: TPS +10.95 ± 0.20 (better); MSPT P95 0.016× [0.015, 0.016] (better); CPU 1.77× [1.73, 1.82]

### 2,000 mobs plus redstone and hoppers, other players 48 chunks away

| Server | Runs | Failed | TPS | TPS near the load | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 29.6 ± 1.5 | 33.8 ± 1.6 | 90 ± 6 | 0.78 ± 0.04 | 460 ± 2 |
| Folia | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 31.0 ± 1.6 | 35.0 ± 1.8 | 84 ± 12 | 0.84 ± 0.05 | 458 ± 1 |
| Canvas | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 24.1 ± 0.9 | 29.7 ± 1.0 | 65 ± 35 | 0.65 ± 0.02 | 458 ± 3 |
| LightCone | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.1 | 18.9 ± 1.1 | 22.8 ± 0.7 | 76 ± 7 | 0.67 ± 0.03 | 405 ± 2 |

- LightCone compared with Paper: TPS near the load +0.00 ± 0.00 (worse); MSPT P95 0.67× [0.65, 0.70] (better); CPU 0.87× [0.85, 0.89]
- LightCone compared with Folia: TPS near the load +0.00 ± 0.00 (no clear difference); MSPT P95 0.65× [0.62, 0.69] (better); CPU 0.80× [0.75, 0.85]
- LightCone compared with Canvas: TPS near the load +0.00 ± 0.00 (no clear difference); MSPT P95 0.77× [0.75, 0.79] (better); CPU 1.03× [1.01, 1.06]

### 2,000 mobs plus redstone and hoppers, other players 20 chunks away

| Server | Runs | Failed | TPS | TPS near the load | TPS, lowest 5% | MSPT P50 | MSPT P95 | MSPT max | CPU cores | Memory (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Paper | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 29.4 ± 1.0 | 33.2 ± 1.3 | 85 ± 5 | 0.77 ± 0.03 | 460 ± 2 |
| Folia | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.1 | 30.7 ± 0.9 | 35.0 ± 1.5 | 84 ± 13 | 0.83 ± 0.03 | 458 ± 1 |
| Canvas | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 23.0 ± 0.6 | 25.8 ± 0.6 | 81 ± 4 | 0.61 ± 0.02 | 458 ± 3 |
| LightCone | 5 | 0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 20.0 ± 0.0 | 18.4 ± 0.9 | 20.1 ± 0.9 | 72 ± 1 | 0.61 ± 0.03 | 405 ± 2 |

- LightCone compared with Paper: TPS near the load +0.00 ± 0.00 (no clear difference); MSPT P95 0.61× [0.59, 0.63] (better); CPU 0.78× [0.76, 0.81]
- LightCone compared with Folia: TPS near the load +0.00 ± 0.01 (no clear difference); MSPT P95 0.58× [0.54, 0.61] (better); CPU 0.73× [0.69, 0.76]
- LightCone compared with Canvas: TPS near the load +0.00 ± 0.00 (no clear difference); MSPT P95 0.78× [0.76, 0.81] (better); CPU 0.99× [0.96, 1.02]

In the two cells with mobs plus contraptions, we checked how often every redstone clock and hopper ran, and all four servers were exactly right. These cells also contain 2,000 mobs, so their MSPT covers more than redstone and hoppers.

The cell with common plugins has no Folia or Canvas, because they refuse to load Vault and EssentialsX. They can load the other three.

With 200 players spread out, there are about 41,500 entities on Canvas and LightCone, and about 44,300 on Folia. Folia spawns more because only mobs within the simulation distance count towards each player's mob cap. See `mob-cap-full-range` in [Configuration](configuration.md). This accounts for part of the difference in CPU use from Folia.

## With many heavy plugins

48 simulated players and 43 plugins, including demanding ones such as LevelledMobs, EliteMobs and BetonQuest. 2 of them fail to load on both servers because the test environment has no internet access, so 41 are enabled. Folia and Canvas enable only WorldEdit and are therefore not listed.

This was measured separately from the results above, on 2026-12-31 and with LightCone version `55670ee`. There were 2 rounds on each of two machines, with both servers running at the same time on the same machine, 60 seconds of warm-up and 300 seconds of measurement. These are the medians of the 4 runs:

| Server | TPS | Longest stall in each run |
| --- | ---: | ---: |
| Paper | 4.5 | 11.5 s |
| LightCone | 17.1 | 0.3 s |

The two machines are not equally fast. On one, LightCone got 14.3 and 14.9 TPS and Paper 3.0 and 3.2. On the other, LightCone got 19.3 in both runs and Paper 5.7 and 5.8. LightCone never stalled for more than 0.4 seconds. Paper's longest stall was 23.6 seconds. No players were disconnected on either server. With plugins this heavy, both servers stay below 20 TPS.

**LightCone usually stalls longer right after everyone joins.** From the first join until measuring started, about 2 minutes, LightCone's longest stall was 1.8 to 4.0 seconds in each run, and Paper's was 0.6 to 5.2 seconds. LightCone's was the longer one in 3 of the 4 runs. Many chunks load at that point, and some plugins queue one synchronous task for every chunk. All regions wait until those tasks are done.

Earlier versions were measured with the same plugins and number of players: `ceeff6b` got 11.3 TPS (Paper got 3.2 alongside it), `b35ab53` got 8.0 and `0bcdfec` got 3.5. The longest stall in each run was 0.4, 0.8 and 15.6 seconds. Two different machines were used this time, and Paper's numbers went up as well, so the difference from those older numbers is not all due to LightCone. Most of the gain since `b35ab53` comes from fewer repeated checks when plugins read and write the world directly, and from converting common text faster. In `0bcdfec`, synchronous work queued by LevelledMobs piled up and was then done all at once. It is now done in batches, and every region gets to finish a tick first. [Section 8.6 of the design](design.md#86-cost) explains how.

## Running for 24 hours

60 simulated players are spread over 10 places, about 1,500 to 2,200 blocks apart. They leave and come back from time to time, about 3,700 joins in 24 hours. They walk, mine, place blocks, open chests, fight, die and respawn, teleport, and travel to the Nether and the End and back. The three runs were on three machines, from 2026-12-31 to 2027-01-01, with LightCone version `9bfcd59`. The 12 plugins are Vault, EssentialsX (with Chat and Spawn), LuckPerms, WorldEdit, WorldGuard, CoreProtect, GriefPrevention, Multiverse-Core, PlaceholderAPI and Chunky.

| | LightCone, no plugins | LightCone, 12 plugins | Paper, 12 plugins |
| --- | ---: | ---: | ---: |
| Crashes, watchdog warnings, damaged saves | 0 | 0 | 0 |
| TPS in the worst hour (lowest 5%) | 20.0 | 20.0 | 11.5 |
| Memory after a full collection, start → end | 932 → 853 MB | 968 → 1,129 MB | 1,259 → 3,368 MB |
| Offline players still in memory at the end | 294 | 933 | 2,233 |

All three shut down normally when the time was up. After a restart, all 60 players could join, with the same inventories and positions.

**Objects of offline players stay in memory.** The target set before the test was that, without plugins, they must not keep increasing. That target was not met. LightCone and Paper then each ran for 4 hours without plugins to find out what keeps these objects. It is mostly mobs that are still alive: in vanilla they remember their target, whom they hit and where damage came from. Paper does the same. After 3.5 hours it had kept 101 extra, and LightCone 11, but the number varies a lot between runs. Memory use in the run without plugins did not grow because of it, so the vanilla behaviour stays as it is.

Limits of this test: the map is superflat and natural slime spawning is blocked. The simulated players have no physics and wear diamond armor. Of the 12 plugins, Multiverse-Core, PlaceholderAPI, Chunky and WorldGuard are only installed, not exercised. Nothing longer than 24 hours has been tested yet.

## What single features change

| Item | Folia's approach | LightCone |
| --- | ---: | ---: |
| Distance at which two players run separately (view distance 7) | about 91 chunks | about 25 chunks |
| Memory still in use after a full garbage collection, 200 players online | 498 MB | 313 MB |
| Advancement data per player, 200 players online | about 870 KB | about 51 KB |
| 6,144 containers with ordinary items | 39 MB | 25 MB |
| 6,144 containers full of enchanted gear, books and shulker boxes | 630 MB | 125 MB |
| Saving on shutdown with 200 players spread out (8 processors) | about 40 s | about 14 s |
| The same, but killed 5 seconds after the stop command: players already saved | 0 / 200 | 200 / 200 |

The first two memory rows were measured in a flat world with players standing still. Very little is loaded there, so the totals are much smaller than above.

In a separate test with a flat world and one player, each tick took about 30% less time with 2,000 mobs. The design explains [how regions are divided](design.md#4-splitting-the-world-into-regions), [large numbers of mobs](design.md#62-large-numbers-of-mobs) and [memory](design.md#9-memory).

## How we decide what is faster

- One fixed version, 5 rounds per cell, with the order of the four servers rotated every round.
- The main metrics are TPS, the lowest 5% of TPS and MSPT P95. A server is called faster or slower only when the confidence interval shows a difference. Otherwise the result is reported as no clear difference. These rules are fixed before the runs start. The comparison uses unrounded numbers, so a difference shown as +0.00 can still be marked better or worse.
- The scenarios and tools are in [`benchmark/`](../benchmark/contract/README.md). The scripts that ran and summarised every run are in `benchmark/matrix/`.
