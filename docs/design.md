# LightCone core design

<kbd><b>English</b></kbd> [<kbd>繁體中文</kbd>](design.zh-TW.md)

LightCone is a single-process, multi-core Minecraft Java Edition server. It is based on Folia 26.3, with its changes applied on top as patches. This document explains how the core works, which conditions must never be broken, and where it differs from Paper. The phases, the division of work and the acceptance criteria are in [plan.md](plan.md).

The original ideas come from 廢土貓大 (LogoCat). [credits.md](credits.md) lists where each idea comes from and where this design takes a different approach.

## 1. Problems to solve

Folia gives players who are far enough apart a thread of their own, but four problems remain:

| Problem | Cause | What LightCone does |
| --- | --- | --- |
| Players have to be very far apart before they separate | Outer chunks that only exist to prepare terrain also count as part of a region | Only fully loaded chunks affect how regions are split (section 4) |
| A crowd in one place can only use one core | A region runs on the same thread from start to finish | Read-only calculations are shared among several threads, then written back in order (section 6) |
| Plugins that do not declare support cannot be loaded | Plugins assume that the world has a single main thread | Plugins run in a queue, and the other regions pause when a plugin has to cross regions (section 8) |
| You cannot tell who is lagging | Metrics are per region and not weighted by the number of players | The main metric is the ticks each player actually gets (section 10) |

Out of scope: splitting players across servers, modifying the client, and claiming that the behaviour is identical to Paper.

## 2. Terms

- **Section**: a grid cell used for splitting regions. Its side length is a power of 2, in chunks. It is not the 16-block-high section of a chunk.
- **Region**: a group of connected sections. At most one thread runs it at any time.
- **Own**: a thread owns a region while it is running that region, or while it holds exclusive access. Only the owner may read or write the world state inside a region.
- **Unit of work**: processing that cannot be divided, such as one entity, one block entity, one packet or one scheduled tick. Between two units of work, no operation is half done.
- **Buffer**: sections in a region that contain no fully loaded chunk and only keep neighbours apart.
- **Holder**: the object in the chunk system that stands for one chunk position. It does not mean that the chunk is loaded.

## 3. Invariants

Breaking any of these is a bug. It must not be worked around by relaxing a check.

**Regions**

- **R1** A region has at most one owner at any time.
- **R2** Ownership is always checked before world state is read or written.
- **R3** Every fully loaded chunk belongs to the same region as the sections within the buffer distance around it.
- **R4** A running region is never merged or split. While it runs, it can only add chunks inside its own buffer.
- **R5** Holders that do not count towards region splitting carry no world state: no `LevelChunk`, no entities, no POI, and no region tasks waiting to run.
- **R6** Registering, unregistering and taking work references on the same section exclude each other. The ticket lock guarantees this.

**Parallel work inside a region**

- **P1** The parallel phase only reads and never writes. The region thread does not write during it either.
- **P2** Only the region thread writes results back, in the same order as the vanilla tick. Before writing, it checks again that the preconditions still hold.
- **P3** The parallel phase fires no events and calls no plugins.

**Plugins**

- **T1** Synchronous code of queued plugins only runs while holding the token.
- **T2** Only the thread that holds exclusive access can access the world outside its current region. While exclusive access is held, all other regions are stopped and make no further progress. The only exception is threads that are stuck on each other's locks.
- **T3** When another thread has stopped where it waits to notify plugins, the holder of exclusive access can access that thread's region, because the server allows plugins to change the world at that point anyway. If the thread is halfway through something else, this is not allowed. It first has to reach a place where it can stop, while exclusive access is being acquired.
- **T4** A thread may wait for the token while holding a lock, but mutual waiting must be detectable, and one side has to resolve it by yielding or throwing an exception. The owners of the chunk system's ticket lock and scheduling lock cannot be looked up, so a thread that holds one of them must not wait for the token or for exclusive access.
- **T5** Once used, exclusive access is kept until the current unit of work ends. A thread whose region was accessed by someone else while it waited for the token also acquires exclusive access when it wakes up, and keeps it just as long. During this time, ownership checks that throw an exception can acquire any region. Once control is back in core code, checks that only return yes or no are true only for the current region. The core uses them to skip objects that are not its own.
- **T6** A handler acquires exclusive access before it reads state that other regions can change, so the world it sees is consistent.
- **T7** State that the core read before notifying plugins must not simply be used again after waiting. The core either acquires the token before reading, or checks again after it has waited.

**Order of acquisition**: token and exclusive access → ticket lock → scheduling lock → regionizer lock. Waiting in the opposite direction is not allowed.

## 4. Splitting the world into regions

### 4.1 Why regions become too large

The chunk system creates far more holders for each player than there are chunks the player can see. With a view distance of V, the fully loaded radius is about V+2, but ticket levels keep weakening outwards until they reach the level limit. That leaves about 11 more rings of holders outside. These outer rings are only dependencies for terrain generation. They do not tick and are not sent to players, but they take part in region splitting all the same.

### 4.2 What counts towards region splitting

A holder counts if any of the following is true. It is only removed when none of them is:

1. Its ticket level is no higher than the fully loaded level (33). It is registered at the moment the level changes, without waiting for the chunk to finish loading. Otherwise the loading tasks might not find a region.
2. The holder still carries a `LevelChunk`, loaded entities or POI.
3. It has a **work reference**: a region task queued for this chunk, or a feature that needs this position to always have a region.

Several places used to keep regions alive with tickets of the lowest level, for example task queues, the region scheduler for plugins, and the transition while a player disconnects or teleports. These tickets no longer count towards region splitting, so all of these places have to use work references instead. If any one of them is missed, its data has nowhere to go when the region splits.

Each player always has a ring of work references around them. Chunk loading is rate limited, so a fast player may reach a position that does not count towards region splitting yet.

### 4.3 Downgrading

After a chunk drops from fully loaded to an outer level, its `LevelChunk` and entities stay in the holder, and its block entities stay on the region's list. Unregistering it right away would make the region lose this data and fail at the next split. Keeping it forever would leave a trail behind players.

The owning region handles it in this order:

1. Once the chunk has been downgraded for longer than the configured time and no neighbour is using it, take the data out while holding the ticket lock and the scheduling lock.
2. Unload and save without holding the locks. The chunk stays registered during this time.
3. Take the locks again and **check all conditions once more**. Unregister only if they are met, and keep the holder.

If the chunk is upgraded again on the way, it stays registered and the normal loading process takes over. The result is the same as an outer chunk that was never loaded, a state that already exists when a server has just started.

### 4.4 Holders without a region

Ticket expiry, unloading and saving used to be handled by the owning region. If the section of an outer holder belongs to no region, a background task first **reserves** the section and then handles it:

- Reserving creates no region and no neighbours, so it cannot connect the regions on either side.
- Only one section is reserved at a time, and the task must not wait for the disk while handling it.
- When a region expands into a reserved section, the section is created as usual, but the whole region can only run once the reservation is released. Releasing it must wake the region up.

Because of R5, the background task only ever touches holders without world state.

### 4.5 Buffer and grid

The buffer has to satisfy two things at once:

- A region owns everything within 2 chunks of each chunk that it ticks. Block updates reach up to 25 blocks and depend on this distance.
- The ticking chunks of any two regions are at least 6 chunks apart. In simulations, ordinary mechanics with a sensing range of 48 blocks did not cross the border at this distance.

The gap is based on the furthest that anything can have an effect within one tick, not on the current speed of objects: an object at rest can also be pushed within the same tick. Two regions whose areas of influence do not overlap can run at the same time, and their tick counts do not have to be synchronised. Mechanics without a distance limit cannot be covered by a gap. They are always handled at the border (section 5).

Mechanics that need a larger area are handled separately:

- Collision checks only treat chunks that really belong to another region as walls. Folia treats a position as a wall if anything within 4 chunks is not its own, even when there is no other region nearby.
- Raids, and teleports within one region, ask for an owned area no larger than the buffer. Teleports by commands, plugins, pets and ender pearls all use the same area, and complete immediately in the same cases as with a buffer of 8 chunks.
- When the dragon dies in another region, the kill is recorded first and the 8 chunks around the altar are loaded. The gateway is only created once the region owns all of them. If the server stops before that, the rest is done the next time a player comes near the altar.
- The area that a structure block or a jigsaw block works on can be larger than the current region. The whole area is then loaded first, and the block runs once everything has merged into one region. This takes a few more ticks, and the blocks it places are the same as in vanilla. With `regions.wait-for-chunks` turned off, it runs right away as on Folia and fails when it reaches another region.
- When a plugin marked as supporting Folia searches for nearby entities, the search goes ahead even if the area reaches another region. Entities there are left out, and the log names the plugin. A plugin that spawns something only when it finds nothing nearby may therefore spawn more than it should. A search centered in another region first obtains that region, as set by `plugins.borrow-regions`, and is refused if it cannot. Searches for points of interest and lightning rods work the same way. With the default settings, the loaded chunks of two regions are normally at least 96 blocks apart, so shorter searches are not affected; the gap can be smaller for a moment while both sides are loading chunks. Folia's regions are larger, so such a search rarely crosses a border there; when it does, Folia throws an exception. With `plugins.partial-searches` turned off, it is handled the way Folia does.

The fully loaded area is usually already larger than the ticking area, so the extra buffer outside it is smaller than Folia's 8 chunks. The buffer is set with `regions.buffer-sections`. The default is 1 section, which is 2 chunks, and a setting that works out to less than 2 chunks is raised automatically. With `regions.precise-borders` turned off, collisions, teleports within one region, the dragon and entity searches by plugins are handled the way Folia does, and the buffer is at least 5 chunks.

With view distance V, section side s, creation radius c and merge radius m (both in sections), the shortest distance at which two players standing still belong to two regions is about `2(V+2) + 1 + (2c+m)·s` chunks. At view distance 7:

| Setting | Distance |
| --- | --- |
| Folia's default (s=16, c=1, m=1, including the outer rings) | About 89–104 chunks |
| Fully loaded chunks only, s=2, c=4, m=1 | 36–37 chunks |
| Fully loaded chunks only, s=2, c=1, m=1 | 24–25 chunks |

The third row is the default. On a server, regions merge within 24–25 chunks and separate again at 27–28 chunks. The second row is the previous default, measured at 36–37 chunks; with this feature turned off it is 91–98. Mechanics, raids, item conservation, and arrows and ender pearls crossing the border gave the same results with both buffers.

A smaller buffer means more frequent merging and splitting, but each region has less to do and the server is faster overall: with 13 players moving around, the average TPS per player was 19.55–19.96 on three hosts, compared with 16.53–19.88 for the previous default.

Because of grid alignment, the distance at which regions are guaranteed not to merge is `s−1` larger. Shrinking s further to 1 would only save 1–2 chunks but need 3.6 times as many sections, which is not worth it.

The fully loaded areas of two regions never overlap. All chunks and entities a player can see are in that player's own region, so nothing has to be displayed across regions.

### 4.6 Merging and splitting

- Split checks keep Folia's timing: when a region finishes running. The threshold is different: the check runs as soon as there is any empty section. Folia waits until a sixth of the sections are empty, so the larger a region is, the later it splits. In simulations, a region with 50 players only separated at 121 chunks. With this change it separates at 26.
- Unloading late avoids repeated merging and splitting: after a chunk leaves a player's range, it is only unloaded once the player has moved 2 chunks further. At view distance 7, regions merge at about 25 chunks and separate at about 28.
- Splitting only looks at the merge radius: two sides separate once they are too far apart to merge again. Folia uses the larger of the merge radius and the buffer, so a larger buffer delays the split. With `regions.early-split` turned off, regions split the way Folia does.
- Players, entities or scheduled tasks that have nowhere to go during a split are logged and moved to any one of the new regions. They must not stop the whole server. Entities go first to the region that owns the chunk they are registered in, and that region pulls their coordinates back into the registered chunk. The region that receives a scheduled task sends it back to its original position, where it runs.
- Entities riding each other are always in the same region, so that other code can directly read and write the vehicle and the passengers of its own entities. Only three moments can separate them, and each is handled on the spot. Entities in different regions, and entities that are still on the way to a teleport destination, cannot start riding each other. If the vehicle or a passenger is already in another region when an entity is added to the world, the ride ends first and the entity is then added. The region of the other one updates its side. Entities that a split would place in different regions stop riding first: the passenger stays where it is, and no dismount event is fired. The last case only happens in the tick in which a plugin makes a distant entity ride and its position has not been updated yet.
- During a merge, both sides may have scheduled tasks for the same section. They have to be merged deadline by deadline and must not simply overwrite each other.
- During a merge, block and fluid ticks and the absolute deadlines of entities and block entities are all shifted by the time difference between the two sides, so the remaining time does not change.
- For mechanics that trigger on "current time divided by a period", the phase has to stay with the chunk. They cannot simply switch to the time of the other region. Otherwise periodic work might not trigger for a long time while regions keep merging and splitting.
- After a merge or a split, entities and block entities still run in the order in which they were originally added. If the order changed, two hopper minecarts competing for the same item, or the push from a series of TNT, would give different results.
- The speed of objects does not decide whether regions merge. Speed does not reveal an object that is only accelerated within the same tick, or updates that spread without movement. And expanding in all directions by the highest speed would merge many regions that the object never passes through.

### 4.7 Parking idle chunks (experimental)

With `regions.park-idle-chunks` on, a fully loaded chunk outside the simulation distance is "parked" when nothing in it can change: it leaves the lists of its region and no longer counts when regions are split. In a flat world with view distance 7 and simulation distance 4, two players who stand still normally have to be 25 chunks apart to be in separate regions. With parking, 17 chunks are enough. It is off by default.

- The content of a parked chunk is frozen. Every region may read it, and none may change it. A region that needs to change it acquires that place first and takes the chunk back ("wakes" it) before the change.
- Chunks that can still change on their own, or that are in use, are not parked. That includes chunks with scheduled ticks that are not due yet, villager workstations and beds (POI), blocks that listen for vibrations, containers that are open, and mobs that a player can see or that are leashed, ridden, trading or part of a raid.
- A chunk is saved before it is parked, and is not rewritten when the content is the same. It is not auto-saved while parked, because it matches what is on disk. `/save-all` and stopping the server check again for changes that were missed.
- Parked mobs can still be found, and still count towards the mob cap of each player. Waking a chunk makes up for the time it was parked, so the result is the same as if it had stayed outside the simulation distance.

Parking and waking both cost time, so a chunk is parked only after it has stayed at the edge for `regions.park-delay-ticks` (1200 by default, which is 60 seconds). With a delay of only 3 seconds, chunks that players pass are parked and then woken as they come closer: with 13 players walking on normal terrain, CPU time rose by 12–19%. With 60 seconds it rose by 2–3%. More is also written to disk: 22–25% more was measured with the 3-second delay.

The number of regions barely changes while players keep moving. The benefit comes when they stay in one place, so this suits servers where players spend most of their time at bases and farms. Turn it on only when it helps.

## 5. Interaction across regions

The buffer only covers mechanics whose reach has a limit. Other mechanics have to be handled at the moment they cross the border. A wider buffer does not help.

| Category | Examples | What we do |
| --- | --- | --- |
| Within 48 blocks, with a fixed limit | Containers, comparators, single pistons, redstone dust, ordinary explosions, sculk sensing, most targeting, villagers looking for a job site | Covered by the buffer, nothing special is needed |
| Can travel far within one tick | Fast projectiles, entities pushed by explosions, instant chains of block updates, chains of piston events | Check before crossing and hand the remaining movement to the next region; block updates run after the two sides have merged (5.1) |
| Fixed range that exceeds the buffer, and writes | Raids (about 104 blocks), the ender dragon arena | A raid only needs to own an area around its center that is no larger than the buffer, and a step that reaches another region is skipped. When the dragon dies in another region, the area around the altar is loaded first and the exit is created once all of it is owned (4.5) |
| Fixed range that exceeds the buffer, and only affects players or mobs | Beacons, conduits, bells | Only affect the same region. The loaded chunks of two regions are normally at least 96 blocks apart, so players in other regions are normally out of range |
| Fixed range that exceeds the buffer, and only reads | Maps, the search for lightning rods, targeting beyond 48 blocks | Only read their own region: a map only draws terrain there, and only lightning rods and targets there are found. Checks for whether a player is nearby, such as those of spawners, also use the position that every player publishes each tick |
| Any distance | Ender pearls teleporting their owner, pets teleporting, loyalty tridents, portals, respawning | Load the destination first, then hand over the entity; it takes effect at least 1 tick later |
| Must stay together | All entities riding each other, both ends of a lead, players with the same container open | Treat them as one group: release them before crossing, or move them together |
| Shared by the whole world | Weather, time, sleeping, scoreboards, the global mob cap | Collected by the global region; other regions read snapshots or send messages |

### 5.1 Handoff

Folia stops projectiles at the border and drops block updates that reach it. Here they are handed over instead:

**Moving entities**

- When an entity would leave its own region within one tick, it leaves together with its remaining movement. Along the way, the regions that own the chunks check for collisions segment by segment, and the region at the end finishes the tick.
- The entity is completely removed from the source region before it is placed at the destination. On the way it belongs to no region, and only the region that is currently handling it can access it.
- A vehicle and all its passengers move as a group. If any step fails, the whole group is put back where it started.
- An entity that is removed on the way is not placed into the world again. If a vehicle is removed, its passengers go back to where they started.
- There is a quota for chunks that have to be loaded along the way (the `handoff` settings). When the quota is used up, the entity only arrives a little later. It is not lost.
- When the server stops, entities on the way are put back into the chunk they started from before saving.

**Block updates and player actions**

- When an update may reach something that is not entirely owned, that update is queued as a task at the target position. This makes the two regions merge. The update runs after the merge, and it runs only once.
- When the same thing happens while a player breaks or places a block, the packet goes back into its own queue. After the merge it is handled in the original order.

**Results that involve players in other regions**

- Kill scores, statistics, advancements and death messages are handed to the region the player is in. If the player is logging out, they are handled before the player is saved.
- Ender pearls publish their current state every tick. The owner may log out and take the pearl along, or the pearl may hit something. Only the one that happens first counts, so the pearl is never duplicated and never disappears from both sides.

If the terrain at the destination changes within the same tick, the order may still differ from a single-threaded server.

### 5.2 Teleports, respawning and their events

Folia first moves the entity out of the world and then puts it down at the destination. There is no moment in between at which this can be cancelled, so the events for respawning, changing worlds, portals and most teleports are not fired. Here it works like this instead:

- When a plugin listens, the entity stays where it is at first. If the destination has to be searched for (respawn points, nether portals, leaving the End), it is found in the background first. Then the event is fired in the region the entity is in, and only after that does the entity leave the world. If the event is cancelled, it is as if nothing had happened. If the entity dies, goes offline or is teleported elsewhere while waiting, this teleport is void.
- When the coordinates of the destination are fixed (entering the End, End gateways), the entity leaves the world right after the event, and the destination is loaded afterwards. This way the entity does not fall into lava below the portal while waiting. The End platform can only be built once the End is loaded. If the server stops during this time, the entity returns to its original world.
- A vehicle leaves together with all its passengers. They are not separated first.
- A handler may teleport the entity away, remove it, or change who is riding whom. After every event, we check again that the whole group is still in the current region. If it is not, this teleport is abandoned and reported as failed.
- While a player is disconnecting, a plugin may teleport them or ask for a respawn from the quit event or an inventory close event. The player is no longer handed to another region at that point: `teleportAsync` reports failure and the respawn request is ignored. Otherwise the player would stay in the online player list after leaving. A queued plugin can still teleport the player synchronously. The remaining steps then run in the destination region, and the item on the cursor drops there, as in Paper.
- When no plugin listens, the original flow is used and there is no extra cost.
- When a player is teleported to another region of the same world, screens opened by plugins and the items on the cursor and in the crafting grid are kept, as in vanilla. Screens of blocks such as chests are still closed, because the distance to the block can no longer be checked. With `travel.keep-open-screens` turned off, every screen is closed before the teleport, as Folia does. When you come from CanvasMC, its behaviour is used: the screen is closed before the player leaves the region, and plugins and the client are told. Its regions are larger: when the destination is already loaded and close enough to always be in the same region there, the player does not count as leaving and the screen stays open.
- `events.native-plugins` decides whether plugins that declare support for region threads receive these events. When you come from CanvasMC, only queued plugins are told: the others did not receive the events on the old server, so their handlers may never have run. The same goes for a server that ran Folia before, where this is written as `false` on the first start: plugins written for Folia often check for a change by themselves, and would handle it twice if they also received the event. The same applies to `WorldSaveEvent`: Folia does not fire it for autosaves, and CanvasMC does not fire it for `/save-all` or `World.save()` either.

### 5.3 Keeping the server running after an error

An exception thrown while a region is running stops the whole server. Saving a player, disconnecting a player and stopping the server now handle each step separately:

- When a step fails, the player and the step are logged, and the other steps still run.
- Data that has been saved at logout is not written again. A vehicle is saved together with the player and then removed from the world. If a later step failed and the player were saved once more, the vehicle and the items in it would disappear.
- The same name can only log in once the player is confirmed to have left the world and the player list. If the player cannot be removed, the name stays reserved until the server restarts. The world never contains the same player twice, and items are not duplicated.

On shutdown, players are saved before chunks, as on Paper; Folia does it the other way round. If a panel loses patience and kills the server, the inventories and positions of the players are already stored. Once all regions have stopped, every free core compresses chunks. All files are written first and then waited for at the same time. With 200 players spread out, this shortens a shutdown from about 40 to about 14 seconds on 8 processors, and from 70 to 82 seconds to 25 to 27 seconds on 4 processors, with the same content saved. Both can be turned off (`saving.players-first-on-shutdown`, `saving.fast-shutdown`).

`/save-all` does not stop the server. It fires `WorldSaveEvent` first, so data that plugins write to entities and chunks at that point is part of the same save. Then each region saves its own players and chunks on its own tick. At most a quarter of the threads save at the same time, and the other regions keep running. The global thread prepares the data shared by the whole world. With `flush`, a separate thread waits for the disk before the command reports success. Regions save at different moments, so an item that moves from one region to another in between may be stored twice or not at all, as with autosaving.

When a task that the server queued for a region or an entity touches another region, it is logged and only that task is given up. The tasks behind it still run:

- If a player cannot be placed while logging in, they are asked to reconnect and their name is released. The vehicle they were riding when they left and their flying ender pearls stay in the save and return to the world at the next login.
- If a teleport fails halfway, the entity is first added to the destination completely, so it does not disappear. A player who is riding something is disconnected and saved at the destination.
- If an end gateway fails to find its exit, the search state is cleared and the next entity that enters searches again.

With `regions.skip-failed-tasks` turned off, the whole server stops, as on Folia. The same switch also covers mobs, block entities, player connections and each step of the world tick. We have found one case in normal play that triggered this, and it is fixed: a pet was about to teleport to its owner, but the chunk there was not loaded yet.

When a plugin keeps calling itself, the stack can run out at any step. If that is in the middle of a change to the core, the whole server may stall. This is handled in three places:

- Most often, what a plugin does in an event fires the same event again. When events are nested many levels deep and little stack is left, plugins are no longer notified, as if the plugin itself had thrown a `StackOverflowError` (`crash-protection.stop-endless-events`). At that point the core has nothing half changed, and there is enough room to log the error.
- Java initializes a class when it is first used. If the stack runs out right then, the class can never be used again. The classes for events and for handling errors are now prepared during startup (`crash-protection.prepare-classes`).
- When a plugin calls itself directly, without events, the server first checks that enough stack is left before it loads a chunk, changes a block, adds, removes or moves an entity, or changes data of the chunk system (`crash-protection.reserve-stack`), and before it records who holds the plugin token. If too little is left, it throws a `StackOverflowError` while nothing has changed yet. Otherwise the token or a lock would never be handed back, an entity being teleported would disappear, an entity caught between two chunks would belong to neither, and a half-changed block would leave wrong lists in its chunk: the whole server stops the next time the region handles them. The check always comes before the first change. A check halfway through would only make it more likely to stop in the middle. For work made of several steps, such as teleporting, moving into another chunk or removing an entity, the outer check asks for more space than any single step inside.

### 5.4 Time

- Relative counters (entity age, furnace progress, remaining potion time, hopper cooldown) are not affected by merging and splitting.
- Absolute deadlines (scheduled blocks and fluids, pistons, redstone torch burnout) are shifted during a merge, so the remaining time does not change.
- The phase of a period (current time divided by the period) stays with the chunk. Folia reads the global time for some periods, so a region with low TPS may skip exactly the tick that would trigger. Here the time of the region that owns the chunk is used.

## 6. Parallel work inside one region

Every piece of work that can run in parallel has four steps:

1. **Fix the input**: decide the list of things to process. The state of the region does not change during this time.
2. **Compute in parallel**: several threads only read world state and write results into their own buffers.
3. **Wait until all are done**.
4. **Write back in order**: the region thread applies the results in vanilla order. Results whose preconditions have changed are discarded and computed again the original way.

When there is too little work, the region thread does it directly, so that handing it out does not cost more than it gains. Helper threads and region threads share one thread budget. Only idle threads help, so they take no time away from other regions.

Priorities:

| Order | Work | Reason |
| --- | --- | --- |
| 1 | Entity tracking (deciding who can see whom, and producing the contents of packets) | Mostly reads, and gets heavier with more players |
| 2 | Pathfinding | Heavy computation, and some paths can be computed before it is the mob's turn |
| 3 | Targeting and sensing | Many range queries. We tried this and it was not faster, see section 6.2 |
| 4 | Collision candidates for movement | Large gain, but results often have to be validated again |

Items, containers, hoppers, damage, breeding, spawning and redstone always run in order on the region thread. The order between these mechanics matters, and running them out of order would duplicate items or change behaviour.

### 6.1 Entity tracking

The parallel phase only does **filtering**: it finds the players and entities whose visible state differs from what is currently recorded. The result only decides which pairs have to be checked again. It is not applied directly. The region thread then runs the original checks and updates for these pairs in the original order, so neither the order of events nor the contents of packets change. Outgoing packets are written in one batch per connection, and their order does not change either.

Tracking fires plugin events along the way. A plugin may change visibility, or teleport a player or an entity to another region. Therefore:

- **Before** any plugin code runs, the current batch of packets is sent and the remaining filter results are discarded. The remaining entities are handled the original way. The interception point is the shared entry point of events, so events that nobody listed are covered as well.
- A batch of packets can only be closed by the thread that opened it. After a player is teleported away, the new region may already have started its own batch.
- Some plugins take over a player's connection and run their own listeners at the moment a packet is sent. Packets for such a connection are collected in the same way, and are handed to the plugin one by one after tracking has finished and all players have been dealt with. The plugin then sees every packet, and tracking is never interrupted halfway.
- Before and after handling each entity, we check that it is still on the tracking list of this region. Ownership must not be used for this: while a plugin holds exclusive access, entities in other regions also count as accessible.
- After an event, the spawn packet is only sent once we have checked that the player is still watching and that this tracker is still in use.

### 6.2 Large numbers of mobs

When many mobs are close together, most of the time goes into repeated computation, so we remove the repetition first and only then consider running things in parallel:

- When looking for entities in an area, those that cannot be touched are ruled out first, using bounding boxes stored next to each other.
- When a mob senses nearby entities, the distance to each one is computed once and then sorted.
- When a mob looks for a target, line of sight is only checked for candidates that could change the result. If a skipped result is needed later, it is computed from the positions at that time. Skipped checks are also completed before a block changes, before plugin code runs and before switching to another region.
- Mobs such as villagers try dozens of behaviours every tick. Those that cannot start are ruled out first by checking which memories are present.
- When searching for beds, workstations and bells, a table of fixed size records the area already searched.
- When threads are idle, some paths are computed in parallel in advance. A path is only used if its preconditions still hold when it is the mob's turn. Otherwise it is computed again the original way.

Some plugins use reflection to add or remove entries in a mob's lists of behaviours, sensors or memories. When one of these lists changes, the version prepared from it is rebuilt, so the plugin's change takes effect immediately.

After an entity moves, vanilla walks along its path and checks every block it touches, so that fire, pressure plates, portals and liquids can affect it. When none of the blocks in the area can affect entities, the check would do nothing, so all of it is skipped (`performance.harmless-blocks`). Players are always checked, because touching any block counts towards advancements. So are entities that move very far, or whose area contains blocks that are not loaded or belong to another region. With 5,000 mobs in one place, each tick takes about 6% less time.

Within one tick, the server checks many times whether a mob is alive, and each check looks up its health in the data that is synchronised to players. Now the health is also stored on the mob itself whenever it changes, and the checks read it there (`performance.health-lookup`). With 5,000 mobs in one place, each tick takes about 1 to 3% less time.

Plugins often use custom data to recognise their own entities, so they keep asking whether an entity has a certain key, and the answer is usually no. Each set of data now has a 64-bit number that records which keys could be present. If the bit for a key is 0, the key is certainly not there, so there is no need to build its full name and look it up (`performance.data-lookup`). The map that stores the data records the bits itself, and bits are only ever added, so none is lost when a plugin writes to that map directly through reflection or writes from several threads. In tests with many plugins, TPS rose by about 1 to 3% on three machines.

Some plugins list every entity in a world on every tick, and the other regions are stopped while they do. Most of the data needed is in the caches of other cores, so checking entities one at a time means waiting for each one. The needed fields of every entity are now read once beforehand, which lets the processor wait for many of them at the same time, and the usual checks then run as before (`performance.entity-lists`). The values read beforehand are not used in any decision, so the result is unaffected. On two machines, listing about 2,900 entities took roughly 30% less time.

The results are the same as with these settings turned off, with one exception: a mob that stops acting because no player is nearby may keep using an earlier line-of-sight result. The five settings under `entities` and `parallel.pathfinding` can be turned off separately.

In a test with a flat world and one player, with everything turned on compared with everything turned off on the same build, each tick took about 30% less time with 2,000 mobs and about 34 to 37% less with 5,000. Most of the gain comes from doing less repeated work, not from using several cores. With 5,000 mobs a tick still takes about 90 to 170 milliseconds, depending on the machine and how busy it is, which is too slow for 20 TPS.

We also tried fixing all positions at the start of the tick and then computing pushing, sensing and target search in parallel, allowing an error of 50 milliseconds. Once the repeated work is gone, these searches take only a small part of the time, and the region thread still has to do the pushing and confirm each result. With 5,000 and 10,000 mobs, more cores were in use but ticks did not get shorter, so we did not adopt it.

## 7. Scheduling

- By default, the number of threads is three quarters of the available processors. The rest is left for networking, chunk loading and garbage collection. Folia's automatic value is low (only 2 threads on 16 logical processors), so it is not used. A value set in `paper-global.yml` is respected.
- The helper threads for parallel work inside a region share this limit with the threads that run regions. They can exceed it for a moment, because a helper thread first finishes the small batch it is working on.
- By default, the region that is due first runs first, and any thread can run any region. A heavy region does not make other regions wait in line behind it.
- Most regions split off from the same region and share its schedule, so they all start together every 50 ms. They then compete for the cache, memory bandwidth and clock speed, and each one gets slower, while the cores are idle the rest of the time. So when too many regions are already running, a region moves its following ticks 0.25 ms later, until it finds a quieter moment. "Too many" means more than 1.25 times the average number of cores used during the last second. A region that meets others only now and then does not move, nor does one that is already behind. `regions.spread-ticks` turns this off.
- We record the CPU time that each region actually uses. Wall-clock time would include waiting and point to the wrong region as the heaviest.
- Pinning to cores (`cpu.affinity`, experimental, off by default) only works on Linux on physical machines. The core layout that a virtual machine sees may not be real, so pinning turns itself off there. Only the threads that run regions and the helper threads for parallel work inside a region are pinned, and they are checked once per second: threads created by them get all cores back, pinning is lifted for a while when region threads wait longer for a CPU, and it stops when another program changes the available cores. On a physical machine with 16 cores, together with `cpu.region-placement` and with 3 runs per setting: with 200 players spread out, `core` shortened the 95th percentile tick time by about 7% and used about 2.5% less CPU. With 5,000 mobs packed together, the 95th percentile was about 3% shorter and CPU use about 2% higher. `l3` and assigning threads alone made no measurable difference. The gain is small, and pinning is slower when other busy programs share the machine, so it is not on by default. In our tests on Windows, when the cores had other work to do, pinning cut throughput to about half and raised P99 latency from about 2 to about 34 milliseconds. Section 2 of [plan.md](plan.md) lists what has to be verified on Linux.
- Assigning threads by load (`cpu.region-placement`, experimental, off by default): a region that uses 0.25 cores or more counts as heavy, and heavy regions return to the same thread where possible. When that thread is busy, another one takes the region right away instead of waiting. Regions only queue when more of them are due than there are idle threads. They then queue by the time they last started, moved forward by 75 ms at most, because ordering by due time puts a region further back the longer it takes. The global region goes first as long as it uses less than a quarter of its interval, so that time does not slow down in every world. In 8 paired runs with an earlier version, 28 heavy and 150 light regions on 24 threads filled a physical machine with 16 cores, and the slowest heavy region went from 15.3 to 16.2 TPS. With enough threads, TPS did not change, but heavy regions started later (16–81% more at the 99th percentile), so this is not on by default.

## 8. Plugin compatibility layer

### 8.1 Plugin levels

| Level | Condition | How it runs |
| --- | --- | --- |
| Native | The plugin declares support for region threads (`folia-supported` or `canvas-supported`), or is listed in `plugins.native` | Runs directly. When it touches the world on the wrong thread, the server first tries to borrow that region (section 8.3) |
| Queued | All other plugins, and those listed in `plugins.queued` | Can only run while holding the token |

The level applies to a whole plugin. Letting individual handlers skip the queue after a review is planned as an [experiment in phase 3](plan.md#phase-3-relaxing-limits-and-long-term-verification).

A plugin marked as supporting Folia does not necessarily get everything right:

- It still uses `BukkitScheduler`: Folia throws an exception. Here its synchronous tasks stop the other regions before they run, while the rest of the plugin does not queue. With `plugins.legacy-scheduler` turned off, which is the default on a server that came from CanvasMC, this is handled the way Folia does.
- It reads or changes the world on the wrong thread: Folia throws an exception. Here the server first tries to borrow that region (section 8.3), and only throws if it cannot. The first time an exception is thrown, the console names the plugin and the line of code and explains how to make it queue instead. This message can be turned off with `plugins.suggest-queued`.

**Nothing is approved automatically.** We ran static analysis on 849 event handlers from 15 common plugins. It could prove that 0 of them are safe to run in parallel, and only 7 after we had completed the rules for the whole server API. When we read the source code by hand, about a third to a half looked as if they could run at the same time, but that relies on the author having chosen the right concurrent collections and locks. An order such as "check first, then write" is hard to prove from bytecode.

The analyser itself also makes mistakes. Independent tests produced 13 examples that are unsafe but were judged safe, for example private methods of a parent class, default methods with the same name but different parameters, and implementations generated with `Proxy`. The analyser is therefore only used to produce reports for a person to review.

### 8.2 The token

All queued plugins share one reentrant token. Only one thread at a time runs code of these plugins, so the internal state of plugins and the calls between plugins keep their single-threaded assumptions. Because there is only one token, plugins cannot deadlock each other.

These entry points acquire the token: handlers of synchronous events, commands and completions (including their requirements and argument parsing), tasks of the synchronous scheduler, calls to services and public plugin methods across levels, and enabling and disabling plugins. The same goes for code that a plugin hands to the server to be run later, such as custom recipe conditions, chat renderers, and a plugin's own mob behaviours, menus and block entities. If an event has even one listener from a queued plugin, the token is acquired before the first listener is called and held until the last one finishes.

These entry points **must not** acquire the token: tasks of the asynchronous scheduler, events that Paper specifies to be fired on asynchronous threads, and threads that plugins create themselves. On Paper, this code already runs at the same time as the main thread. If it had to queue as well, a plugin that waits for asynchronous work inside a handler would get stuck.

The current tick that queued plugins read is a single global value, not the value of the region they are in. Only then are limits such as "at most so many times per tick" shared by the whole server.

Handlers still run on the threads of their regions. That breaks plugins that remember the main thread or keep data in a `ThreadLocal`, so when a queued plugin and its libraries are loaded, calls that get the current thread are rewritten. These plugins always see the same main thread and share the contents of their `ThreadLocal`s. Threads created by the plugin itself and asynchronous tasks are not affected. With `plugins.shared-main-thread` turned off, nothing is rewritten.

Libraries that a plugin adds to its own class loader with `addURL` while running are rewritten too. The source, signatures and manifest of their classes stay the same as without rewriting.

For players joining, leaving, respawning and changing worlds, and for most player packets that fire events, the token is acquired before the unit of work starts. No other plugin code can run in between. The list of online players therefore only changes while the token is held, and handlers can read it directly. When there are no queued plugins, none of these checks do anything.

When the token is released, a thread that is already awake takes it first. Only when someone has waited too long is the token given directly to the thread that has waited longest. If that thread is asleep, nobody can use the token until it wakes up. On a busy host, waking a thread can take about 1 ms, so with a fixed limit of 1 ms most of the time would be spent waiting for threads to wake up. The core therefore measures how long recent wake-ups took and, depending on the number of waiting threads, raises the limit from 1 ms to at most 30 ms. With `plugins.adaptive-queue` set to `false`, the limit is always 1 ms.

### 8.3 Exclusive access

A plugin that wants to access the world outside its current region needs **exclusive access**: all other regions stop until it is returned. Region threads check once between units of work whether anyone is asking for it. When nobody is, this only costs one extra memory read.

| Mode | When exclusive access is requested | Used for |
| --- | --- | --- |
| Normal | Not requested, only the token is taken | All events |
| In advance | Before any plugin code runs, and before the token is taken | Synchronous scheduler tasks, console commands, enabling and disabling plugins |
| On demand | When it turns out halfway through that another region is needed, while already holding the token | Event handlers and commands entered by players, when they access other regions |

**What "stopped" means**: not running a region, stopped between units of work, or stopped just before notifying plugins while waiting for the token. A thread that is stuck on a lock also counts as stopped if the owner of that lock is the one requesting exclusive access, or has already stopped. Otherwise both sides would wait for each other. Such a thread wakes up once it gets the lock, so when someone else holds exclusive access, the ownership checks in the core also have to wait until it is returned.

When exclusive access is requested **in advance**, other threads can still get the token and finish what they are doing. So nothing is half done at the moment exclusive access is granted, and the semantics are the same as on Paper's main thread.

When it is requested **on demand**, a thread may be halfway through an operation:

- It has stopped just before notifying plugins: its region can be accessed directly, without waiting for it to finish. On Paper, this is the same as another handler of the same event running first. If its region was touched, this is recorded. When the thread wakes up, it acquires exclusive access as well and keeps it until the unit of work ends, because the object it is working on may have moved to another region, and the remaining steps in the core still use it.
- It has stopped somewhere else, for example because it just woke up from a lock: while exclusive access is being acquired, it continues to the nearest place where it can stop. It runs no plugin code on the way.

After exclusive access has been granted, no other thread makes progress. Before that, the handler has only seen the state of its own region, and afterwards the world it sees no longer changes. Code such as "check that the player is online, then take an item from them" therefore works without changes.

Data that only changes while the token is held can be read directly, for example the list of online players. Data that regions can change at any time needs exclusive access before it is read, for example the entity list of a world, or blocks and inventories in other regions. Exclusive access is not needed if only a count is wanted, or if the result only contains objects from the plugin's own region.

Every time the holder of exclusive access passes an ownership check, the "current region" switches to the region that owns the position. All APIs that already check ownership are therefore supported automatically. APIs that use the data of the current region without checking have to be tracked separately. If the target is not loaded, the holder of exclusive access loads it and runs the chunk tasks of that region.

When a plugin searches for entities in an area, only regions with loaded chunks in that area are requested. Positions without a region cannot contain entities and are ignored. If no other region is involved, exclusive access is not needed at all.

While the others are stopped, each region is checked to be unused before it is read or written. Within the same stop, a region that has been checked is not checked again. Once another plugin takes over or the regions resume, everything is checked anew.

For a very large area, such as a whole world, checking every position would run out of memory. The existing regions are walked instead, and only those that overlap the area are stopped. The result is the same. There is no switch for this, because the old way made the server run out of memory.

**Moving entities directly**: a plugin can call core methods that change the position of an entity, or teleport it synchronously. If the new position belongs to another region, both regions are stopped first. The same object then moves over together with its entries in the lists of the old region, its scheduled tasks and its time offsets. A player or a vehicle with passengers is taken apart, each member moves to the new region, and the group is put back together. The regions have to be stopped before the position changes. Otherwise, other plugins that run during the wait would see an entity whose position does not match the chunk it is registered in. Events on the way can remove a member or let it ride something else, and such a member is not put back on the old vehicle. An entity that is moved into a chunk that was never loaded stays there until the chunk loads. If the chunk was unloaded a moment ago and is still waiting to leave its region, the entity is saved together with it. After being saved and loaded again, an entity with a custom class from a plugin becomes an ordinary mob, as on Paper.

**Asynchronous teleports**: when a queued plugin calls `teleportAsync`, the destination is loaded first. The other regions are then stopped and the teleport follows the rules of a synchronous one: a riding entity dismounts first, a player carrying passengers cannot change worlds, and no teleport event is fired for a player who has already left. Plugins marked as supporting Folia follow Folia's rules. So do queued plugins when `plugins.paper-teleports` is off.

**Plugins that declare support but still touch other regions**: some plugins declare Folia support and still read or change the world from the wrong thread. Folia throws an exception every time. Here the plugin acquires the token, and the other regions are stopped until it has finished. Plugins that are written correctly are not affected.

- The first time a plugin does this, it may already have checked the state of its own region, so it must not stop and let other plugins run first. It therefore waits for at most 50 ms and counts as running all that time: nobody can access its region, and everything it checked still holds. If the token does not become free, the exception is thrown. A plugin that keeps waiting for nothing stops doing so for 1 second, then twice as long each time, up to 1 minute, so that its regions are not held up again and again.
- From then on, only the entry point that did this (the kind of scheduled task, the command, the listener or the kind of mob behaviour) acquires the token before it starts, and takes turns with queued plugins. The rest of the plugin still runs in all regions at the same time. An entry point that does not access another region for a minute is forgotten. If it does so again later, it is remembered for twice as long, up to about 17 hours.
- One unit of work waits at most 1 second in total for other regions to stop. After that, the same exception as on Folia is thrown.
- If the token is handed over for a moment while a server operation is half done, because two plugins are waiting for each other's locks, the server waits until the token comes back and then finishes that operation. Only accesses that the plugin starts afterwards throw. When a chest is being broken, for example, none of its items are lost. Once the token is back, the server waits up to 10 seconds for another region to stop. Waiting for the token itself has no limit: if the other plugin uses `join()` without a timeout on something that never finishes, everything stays stopped.
- When a plugin calls the same server method repeatedly on one line of code, the server cannot tell whether a call is the one that had started before the token was handed over, and always assumes that it is.
- When a plugin stops to wait for something (`plugins.yield-while-waiting`), for example with `CompletableFuture.join()`, `Future.get()`, `CountDownLatch.await()` or `LockSupport.park()`, and has waited for more than 50 ms while someone else needs what it holds, the others go first. The plugin itself stays where it is and runs no code. If it had stopped the other regions, it gets exclusive access back before it continues. When other regions are merely busy, sleeping, or in a wait that has a timeout, it waits up to 30 seconds for them to stop. If it only held the token and had not touched another region, it waits for up to 1 second.
  - A plugin may take items out of another region, wait, and then put them back, so regions it borrowed before the wait stay accessible after it. If such a region merged with another one in the meantime, it is looked up again by position.
  - If every region that has not stopped is sitting in a wait without a timeout inside a plugin, it gives up after 5 seconds: those waits may be for this very region, and all regions would stay stopped. After that, any further access to another region in the same unit of work throws the same exception as on Folia, and items it had just taken out may not get put back. The console names the plugin and the line it is waiting on.
  - While the core is halfway through an operation (around an event, or while an entity is being removed), nobody else may access that region: the core may have changed an amount for the moment and will write it back. Whoever needs the region lets the other regions run and waits for up to 3 seconds, then gets an exception. In most cases the plugin is waiting for exactly the one that needs the region. This does not come up on Folia, which does not let a plugin access another region at all.
  - When the core calls into a plugin (for example to fire an event), every other region already accessed in the same unit of work counts as halfway too. The core can work on several regions at once, for example when an explosion hits entities on the other side of a boundary, so there is no way to tell which ones are finished. If a plugin that declares support stops to wait at that point, those regions do not run and nobody else may access them until the wait is over. This does not apply to waits made directly from a scheduled task, or to regions the plugin itself accesses after that call has begun.
    - Waiting inside an event for work in a region accessed earlier therefore never succeeds, and neither does waiting for someone stuck on a lock held by that region's thread. During the wait only its own region and those regions stay stopped; all others keep running. A queued plugin that needs one of them gets an exception after 3 seconds.
    - A wait without a timeout (`join()`, `get()`, `await()`, `park()`) lasts at most 30 seconds. It then throws `NotOwnedException`, the same exception as when another region cannot be accessed. The console names the plugin, the line it is waiting on, what it is waiting for and which regions are stopped. The plugin can still access the regions it borrowed earlier, for example to put items back. A timeout of `Long.MAX_VALUE` counts as no timeout.
    - The server cannot tell what the plugin is waiting for, so a wait for something slow, such as a database or the network, is also given up after 30 seconds. There is no such limit if the plugin has not accessed another region.
    - The original `LockSupport.park()` never throws; here it can. The server cannot tell a loop that waits for one thing from several waits in a row, so `park()` calls less than 1 ms apart within the same notification add up: even if each one is woken quickly, the exception is thrown once they total 30 seconds. A gap of more than 1 ms, or a new notification from the core, restarts the clock, so giving up may also take longer than 30 seconds. `join()`, `get()` and `await()` are each timed separately.
    - A wait with a timeout ends when it normally would: `get(8, TimeUnit.SECONDS)` throws `TimeoutException` after 8 seconds, and the regions borrowed earlier are still accessible afterwards.
    - The same goes for data owned by the global region, such as time and weather. Once it has been accessed, waiting inside an event for work on the global scheduler never succeeds, and the global region is stopped as well.
    - How to fix a plugin: do not block inside events. Put the follow-up work in `future.thenAccept(...)`, and hand anything that touches the world to the region scheduler for that location. If it really has to wait, use a timeout such as `future.get(5, TimeUnit.SECONDS)` and handle `TimeoutException`.
  - If exclusive access cannot be taken back and the plugin gives up, the other regions the core has not finished with stay stopped until the end of this unit of work. They do not run early.
  - When someone is stuck on a lock the plugin holds and has lent it exclusive access for that reason, the plugin does not give that access away while it waits: the lender may be halfway through something and needs it back. Nobody else can move forward then, so this wait lasts until its timeout. If it has none and the 30-second limit above does not apply, it lasts forever.
  - These waits are replaced when a plugin that declares support is loaded. Without queued plugins no class is changed and waits behave as on Folia. In that case, a plugin that touches another region and then waits for it still stops all regions until it gives up.
  - Nothing is given away while a queued plugin is on the stack, because on Paper the whole main thread would be stopped too.
  - Waits that are not covered: `BlockingQueue`, `Condition`, `Semaphore`, `Object.wait`, `Thread.join`, `Thread.sleep`, `ExecutorService.invokeAll`, and `Future` classes written by the plugin itself.
- Anything a plugin decides not to do after detecting multiple regions, or after checking `isOwnedByCurrentRegion`, is still not done while it runs directly. Plugins found to do this in tests are on a built-in list and queue by default (`plugins.queue-known`, which is off by default when you come from CanvasMC). A queued plugin cannot find the classes that only Folia has, and while it is its turn to run, it is told that it owns the position or entity it asks about (`plugins.paper-ownership`), so it does everything the way it does on Paper. Other plugins can be added to `plugins.queued`, and plugins on the list can run directly again through `plugins.native`.
- When a plugin changes an entity's position directly, or calls the synchronous Bukkit teleport, and the entity or its destination belongs to another region, both regions are borrowed before anything is changed. If they cannot be borrowed, the exception is thrown at that point and the entity stays where it was, instead of being moved halfway. Once a plugin has borrowed a region, its own entity classes acquire the token before each tick.

`plugins.borrow-regions` turns this off. The behaviour is then the same as on Folia: every such access throws. It is off by default on a server that came from CanvasMC. Regions are also the same size as there, so every access that worked or failed before still does.

When the plugin code ends, the "current region" switches back to the original region immediately, but exclusive access is kept until this unit of work ends. All regions can still be accessed during that time. The handler may already have teleported the entity that is being processed to another region or even another world, and the remaining steps in the core still use it.

Region data is separate for each world. So when the core gets the region data of another world through an entity, it uses the region of that world that this unit of work acquired most recently and still holds. Functions that change the structure of the world have to check the coordinates and switch the current region first, so that they do not write into the wrong region. If no region of that world was ever acquired, only data that belongs to no region, such as the world time, can be read.

**Mutual waiting**: a plugin may fire an event while holding a lock of its own, while another handler is waiting for the same lock. A thread that waits for the token regularly checks whether the token holder is stuck on a lock that the waiting thread holds. If so, the token and exclusive access are transferred to the waiting thread so that it can finish first, and are then given back. In this case the code of two plugins interleaves. The coordinator cannot prevent that. It can only tell the other side afterwards that the world has changed, so that the core checks again. If this leaves the region that has to be accessed in a half-done state, the API call throws an exception and the name of the plugin is logged. This exception does not occur as long as no plugins wait for each other while holding locks. Waits whose owner cannot be looked up cannot be resolved automatically, except when a plugin that declares support waits for a `Future` or something similar (see `plugins.yield-while-waiting` above). After a timeout, the state of the threads is printed.

The coordinator has more than 70 unit tests. Simulation tests also ran 103,500 seeds with random execution orders without a failure. To check that the tests can find mistakes, 102 faults were planted in the coordinator on purpose and 98 were caught. The 4 that were not caught only make a thread wait longer or wake up later.

### 8.4 Checking again after waiting

While a thread waits for the token, another plugin may have changed what it is working on: an item was taken, a block was replaced, a player left. Using the state from before the wait would duplicate items or overwrite a block that someone else placed. The core avoids this in two ways:

- **Acquire first, then read**: actions that always fire an event acquire the token before they read any state, for example hoppers moving items, furnaces smelting, entities dropping items and mobs changing equipment. They would need the token right afterwards anyway, so it is not acquired more often.
- **Compare only after waiting**: actions that do not always fire an event compare the state again only if they have waited. If it no longer matches, the action is cancelled. The comparison always comes before the first change.

Every place that fires an event is on a list that says which of the two is used, or why neither is needed. In the tests, "another plugin" takes items, replaces blocks or teleports players away during every single wait, and the total number of items is checked afterwards.

### 8.5 Restoring APIs that Folia disables

In order of importance: the synchronous scheduler, synchronous teleports, scoreboards, creating and unloading worlds at runtime, disabled commands and data pack functions.

**Creating and unloading worlds**: this needs exclusive access. When a plugin marked as supporting region threads creates a world, or unloads one with CanvasMC's `unloadWorldAsync`, the server acquires it on the plugin's behalf, and gives up with an explanation if that takes too long. If the call comes from the plugin's own region, creating a world waits by the rules for borrowing regions, and unloading is handed to the global region. With `plugins.borrow-regions` off, the server does not step in. When the server asks on the plugin's behalf, it only holds the other regions for a moment at a time: if one of them is still busy, the rest are released and the server tries again once that region has finished, so they do not all wait for it. Commands that stop every region work the same way. Once access is granted, all other regions are stopped, and the global region is not halfway through the list of worlds.

- A world is created outside any region, in the same environment as when worlds are loaded at startup. Exclusive access is kept until the current unit of work ends, so the plugin can use the new world right away.
- Before unloading, entities and players travelling to or from the world are placed at their destination. Only then is the world checked for players; if there are any, the call returns `false`, as on Paper.
- All regions of the world are then stopped, the world is saved and removed from the list. Anything that tries to enter it later gives up.
- A world can be unloaded from one of its own regions. The rest of that plugin operation still completes, but only in memory; it is not saved.
- On shutdown, the server waits for a creation or unload in progress before it starts saving. Once saving has started, the list of worlds can no longer change: creating a world throws an exception and unloading returns `false`, so two threads never save the same world at once.

**CanvasMC's plugin API**: CanvasMC defines its own events for asynchronous teleports, portals and respawns. With `plugins.canvas-api` on, each step fires CanvasMC's event first and then Paper's. The destination that is set last applies, and either side can cancel. For respawns, Paper's comes first. A plugin that listens to both kinds only receives CanvasMC's. Queued plugins cannot find these classes, so they do not switch to code meant for running in parallel after detecting them.

**Calling the server core directly**: a plugin that bypasses the Bukkit API and calls core methods directly may have no current region, or one that is somewhere else. Methods with a position first switch to the region at that position, methods that look for players search the whole world, and direct operations on a player first acquire that player's region. With `plugins.direct-core-calls` turned off, this is handled the way Folia does.

**Calling the API from a background thread**: Folia throws an exception for any access to an entity from outside the region that owns it. Paper only checks some calls, so many plugins read and change entities from asynchronous tasks or from their own threads. For queued plugins, this works as on Paper:

- They can read and change entities, read blocks, chunks and worlds, and change biomes, the weather, clocks and force-loaded chunks. As on Paper, they may read something that is half changed, and their changes and the server's may overwrite each other.
- Operations that fire a synchronous event, adding and removing entities, teleports, mounting and dismounting, opening or closing screens and kicking players all throw an exception. The check always comes before the first change, so nothing is left half done.
- A player who teleports to another region of the same world briefly belongs to no region. To a background thread they still look alive and valid during that time, and they stay in the world's player list.
- Game events sent with `World.sendGameEvent` run in the region that owns the position, because only that region can reach the sculk sensors nearby.
- What is allowed depends on which check failed. Only checks known not to need a current region are on the list; everything else is refused.
- On Paper, changing the attributes of a mob too often in this way stops the server. Here the background thread changes a copy and swaps it in when it is finished, and the region that owns the mob sends the changed attributes to players.
- Plugins marked as supporting region threading still follow the rules of Folia, except in two cases: asynchronous tasks they schedule through `BukkitScheduler`, and code of theirs that an asynchronous task of a queued plugin calls.

A test plugin called 3,850 API methods one by one from background threads, and the results were compared with Paper. Apart from changing blocks and the operations listed above, it found no other method that works on Paper but fails or hangs here. Each method was tried with one set of arguments, and 120 methods were not tested for lack of suitable arguments.

With `plugins.async-access` turned off, all of these calls throw an exception, as on Folia.

### 8.6 Cost

Let p be the share of the execution time of a single core that queued plugins take. The speed-up is then limited by plugins to 1/p: at most 10 times at 10%, and at most about 3.3 times at 30%. So we have to keep recording how long each plugin holds the token and makes others wait, to show administrators which one to replace. `/lightcone plugins` lists these times.

Exclusive access costs more: all other regions stop. The price is the time until the slowest unit of work finishes, plus the time the plugin takes. Synchronous scheduler tasks run together once per tick, to avoid stopping all regions again and again.

While every region is stopped, the others wait until all of the work is done. `/lightcone plugins` therefore divides the waiting among the plugins by how long each one ran, and shows the time needed to stop every region on a separate line.

We also measured letting unrelated plugins queue separately. With 4 sets of plugins (survival, RPG, economy and minigames) and 18 simulated players per run, the total time plugins spend taking turns improved by at most 1.13 times. Most common plugins are linked through shared services such as Vault and cannot be separated. In the survival and RPG sets on normal terrain, 92–98% of the waiting comes from the synchronous scheduler tasks that stop every region on each tick, which separate queues do not avoid.

We also tried listing entities without stopping the other regions, and stopping them only once the plugin was about to change something. Waiting did go down, but items were duplicated: after a plugin listed the dropped items, a mob in another region could pick one up, and the plugin would then collect it a second time. Plugin code like this is correct on Paper, so we did not adopt the change.

When a queued plugin registers a recipe with a custom condition, every furnace and brewing stand with ingredients in it takes the token on every tick. With 204 furnaces burning all the time, the average MSPT went up in all 6 comparisons, by a factor of 1.09 on average, and the TPS did not change. Brewing stands were not measured.

Measurements show that most of the time goes into taking turns, not into the plugins themselves. With 48 simulated players and an ordinary set of plugins, `PreCreatureSpawnEvent` fires about 200,000 times per second. Plugins spend only 0.8 microseconds on each one, yet it accounts for 90% of all waiting, because vanilla fires it for every position it tries when looking for a place to spawn a mob. With many heavy plugins, synchronous scheduler tasks keep every region stopped for about 46% of the time, mostly because plugins check every entity in the world on each tick. LightCone now gets 11.3 TPS and Paper 3.2, which is still well below 20 ([numbers](benchmarks.md#with-many-heavy-plugins)). Neither problem is fully solved yet.

Taking turns has become cheaper in four places, with the same results as before:

- When several plugins listen to one event, the token is taken only once for the whole event, and moving on to the next plugin only changes whose time is being counted. In a small benchmark, an event with 5 listening plugins went from 761 to 376 nanoseconds.
- Before leaves recalculate their distance to the nearest log, the token has to be taken, because plugins are told when a block changes. When that would mean waiting in line, the distance is now calculated first, and the token is not taken if nothing would change. When many players join at once, about 70% of the leaves end up unchanged. The longest stall in that period was shorter in 5 of 6 comparisons.
- After a plugin stops all regions, it often reads the same entities again and again. The entity now remembers that it has been cleared for reading, so it is not checked again during the same stop. In a small benchmark with 200 entities, each check went from 11 to 2.7 nanoseconds.
- When all regions stop and none of them is halfway through an operation, the whole server is cleared for reading at once, so the region of each entity no longer has to be looked up from its position. If something is halfway through, regions are still checked one by one, and moving entities or changing blocks still requires taking that region. With 46 plugins and 48 simulated players, running side by side with the previous version three times on each of three hosts, the TPS went from 17.1, 13.5 and 11.3 to 18.1, 16.2 and 14.4. This includes the change to mob health above, which adds about 0.2 to 0.5 on its own.

When a plugin calls `runTask` from a background thread, the new task joins the tick that is already running. If tasks arrive as fast as they are done, that tick never ends. Paper behaves the same way, but in LightCone all other regions are stopped while they wait. So when synchronous tasks take more than 250 milliseconds in one tick, plugins that have run at least 100 of them start to fall behind: the rest of their tasks move to a queue of their own, part of it is done in each of the following ticks, and several such plugins take turns. All tasks of a plugin still run, in the same order, and its delayed tasks and timers slow down with it. Other plugins and players carry on. A few long tasks are not put off, because they are usually start-up work that other plugins may be waiting for. Tasks that were put off are finished when the server stops, for up to 30 seconds. A single long task cannot be split, so every region still waits for it.

If the next global tick starts as soon as plugin tasks release the regions, a region may never finish its own tick, and its players stay frozen. So after each such stop, every region gets to finish one tick before the next global tick starts. The wait is never longer than the stop itself, and at most 1 second.

## 9. Memory

1. All players share one set of triggers for advancements and recipes, and each player only records which ones are still waiting. Progress without display information is created when something reads or grants it. Progress with display information stays as it is. The order of saving and granting does not change.
2. Sections with only a few kinds of blocks do not create the lookup tables they never use, and storage without content is shared. The list of blocks with random updates is created when the first one is added.
3. Three ranges in the index of nearby players are not read by anything, so they are no longer registered.
4. Player objects that are not released after logout are recorded with weak references. `/lightcone offline` lists them, which helps to find plugins that do not let go of players.
5. When a chunk loads, the items in chests, barrels and shulker boxes are kept in a compressed form and decoded when something uses them for the first time. If nobody touched them, saving writes back exactly what was read. The compressed form is decoded and compared once right away, and its length and checksum are verified before use and before saving. If they do not match, the contents on disk are used instead. If those cannot be read either, the chunk is no longer saved, so an empty chest is never written.
6. The 5-minute and 15-minute TPS of each region is stored as a summary with a fixed number of slots. For this, Folia keeps a record of every tick for 15 minutes, about 1.5 MB per region. This becomes the main burden as the number of regions grows. When a plugin reads the report for either period directly, the tick count, average, minimum and maximum are exact, while the median and percentiles are approximate.

All but the last one can be turned off separately under `memory`, and then work the way Folia does. With 200 players online, the memory still in use after a full garbage collection dropped from 498 MB to 313 MB, and the advancement data of each player from about 870 KB to about 51 KB.

Containers were tested separately with 6,144 chests, barrels and shulker boxes. Ordinary storage dropped from 39 MB to 25 MB, and containers full of enchanted gear, books and shulker boxes from 630 MB to 125 MB. For containers that nobody touches, loading and unloading take 61 to 77% less CPU time on the region threads. When every container has been opened, they take about 6% more. Entries that cannot be read, such as items that no longer exist, stay in the file until someone opens the container, while Folia drops them the next time the chunk is saved.

The effect of each item has to be confirmed with a heap dump. An item without a clear difference is not adopted.

## 10. Monitoring

- **Player TPS**: the number of ticks that the region of each player actually runs. This is the main metric, because a large number of empty regions would dilute the average over regions. `/lightcone` shows the average, the lowest value and the slowest players.
- The TPS of the worst region, and the share of players below 15 TPS. The [benchmark tools](../benchmark/contract/METRICS.md) compute these.
- How long each queued plugin runs, makes others wait and waits for exclusive access. `/lightcone plugins` shows this.
- The load, tick time, players, entities and chunks of the busiest regions. `/tps`, which comes from Folia, shows these.
- The number of merges and splits, and the time spent in parallel phases. The server counts these, but no command shows them yet.

## 11. Differences from Paper

### 11.1 Differences that come with several cores

Several regions really run at the same time, so these differences cannot be removed:

- Events in different regions have no global order.
- Regions may run at different TPS, so redstone signals or timing across regions look faster or slower on each side.
- The sequence of random numbers is different. A fixed seed does not give the same result as Paper step by step.

### 11.2 What plugins need to watch out for

Paper has a single main thread, and some plugins are written with that in mind:

- For plugins marked as supporting Folia, events run on different threads, so they cannot use `ThreadLocal` as a global variable. Queued plugins are not affected by default.
- Plugins that work directly with internal classes of the server may be incompatible. In a comparison of 628 public plugin files, every internal member that they use directly and that Paper or Folia has also exists here. That a member exists does not mean that it behaves exactly the same.
- Changing blocks from a background thread always throws an exception and leaves the block as it was. On Paper the result varies: `setType(material, false)` succeeds; `setType` and `setBlockData` with physics throw an exception after the block has been changed; and `update()` on a sign or chest returns `true` without storing the contents.
- Removing a chest minecart that contains items, or dropping the item a player is holding, from a background thread throws an exception and the items stay where they are. Paper throws an exception as well, but the items already taken out are lost.
- Calling `World.createExplosion` from a background thread always throws an exception. On Paper it succeeds when the explosion breaks no blocks and no entity is nearby.
- When a background thread reads a block or a mob and no plugin class is anywhere on the call stack (for example, an object made with `MethodHandleProxies` that is handed straight to a thread pool), the caller is not recognized as a queued plugin and gets an exception. Wrapping the call in a lambda is enough.
- By the time a task that an event handler or command scheduled for the next tick with `runTask` runs, entities may already have been updated once; an item that was just dropped may have been picked up, for example. On Paper the task always runs first.
- Until a queued plugin accesses another region for the first time, that region keeps moving on. It only stops after that.
- If a plugin replaces the server's permission check (`PermissibleBase`), that code is not queued and may run on several threads at once. Paper also calls it from background threads.
- When a plugin that declares support stops to wait inside an event, and another region had already been accessed before that event began, a wait without a timeout lasts at most 30 seconds and then throws `NotOwnedException`. Use a callback such as `thenAccept`, or give the wait a timeout. See section 8.3 for details.
- When two plugins call the server API while each holds a lock of its own and waits for the other's lock, their code interleaves, and a cross-region API call may throw an exception. Paper has a single main thread, so this cannot happen there.
- When a queued plugin uses Folia's region scheduler, it should not keep an `ItemStack` from a container and change its amount in a later task. A hopper may have moved the items between the two tasks, and changing the amount then creates extra items. Get the item again within the same task. Synchronous tasks run through the Bukkit scheduler did not have this problem in our tests.

### 11.3 Details of teleports, respawns and event order

A teleport to another region has to wait until the destination is ready, and every region has its own ticks. Some steps therefore happen in a different order, or a different number of times, than on Paper:

- After a plugin teleports a player to another region inside an event, the original action stops there, even if the event was not cancelled: no damage is taken, the block being broken stays, and the item being picked up stays on the ground.
- When a plugin teleports a player to another region inside the dismount event and also cancels that event, the teleport wins: the player arrives at the destination and is no longer on the vehicle.
- When a firework rocket is attached to an entity in another region, it is detached on the next tick, as on Folia. After that, `Firework.getAttachedTo()` returns `null` and the rocket no longer follows the entity.
- When a plugin teleports a vehicle that carries a player to another world, the player moves together with it. Paper makes the player dismount first and mount again on arrival, which adds a teleport event with the cause `DISMOUNT` and the events for dismounting and mounting.
- When a plugin teleports a player to another region inside the inventory open event, or inside the close event of the previous screen, the new screen does not open even if the event was not cancelled.
- When a plugin listens to teleport events, entities that are not controlled by a player keep moving while waiting for the destination.
- Teleporting a player to a world that has been unloaded returns `false`; Paper returns `true`.
- While a player who entered a portal is still looking for the exit, the destination world can be unloaded, and the player stays in the original world. On Paper the whole server stops during that search, so this cannot happen there.
- While a player is watching the end credits, the world they left cannot be unloaded; on Paper it can.
- Vehicles and passengers go through portals together. When the teleport event of a passenger is fired, the passenger is still sitting on the vehicle. If a plugin changes the destination in this event to another world, the passenger gets off and is teleported there separately. Changing it to another position in the world the vehicle is going to has no effect, and the passenger stays on the vehicle. The same applies when a plugin teleports the vehicle itself.
- When entering the End, the `PortalCreateEvent` of the End platform is fired after the teleport event. At that point the player has already left the original world, their position is the arrival position in the End, and `isDead()` is `true`. On Paper they are still in the original world. If the teleport is cancelled, it is not fired and the platform is not rebuilt.
- When a plugin requests a respawn inside the death event, the player only respawns after the death has been handled.
- When `PlayerRespawnEvent` is fired, one charge has already been taken from the respawn anchor. It is given back if the anchor is not used in the end.
- Selectors with a range, such as `@a[distance=..10]`, do not find a player who is teleporting and has not arrived yet. The player can be selected after arriving.
- When the global region falls behind and catches up several ticks at once, `#minecraft:tick` functions run only once although the game time advances by several ticks. Data packs that count with such functions run slower than `schedule`.
- If a region splits while the client has not confirmed a teleport yet, the server sends the same position packet again.

### 11.4 Deliberate differences

These keep terrain and player data from being lost:

- A chunk that failed to load is not saved until it can be read again. Anything built in it during that time is gone once the chunk unloads. Players are warned when they place or break blocks there, and the coordinates are listed when the server stops.
- When a player's data file temporarily cannot be read, or both the current and the previous copy are damaged, the login is refused.

## 12. Changes without a switch

In principle, every change that differs from Folia has a switch, listed in [Configuration](configuration.md). The ones below do not. Turning one off on its own would let different regions modify the same data at the same time, make players' items disappear, or stop the whole server:

| Change | Without it |
| --- | --- |
| Entities riding each other are always in the same region; a respawning player does not take passengers along | Two regions read and write the vehicle and its passengers at the same time |
| After a plugin moves a player or entity to another region during an event, the original region stops handling it, including a player's packets, screens and vehicle | The original region modifies a player or entity that another region is already handling |
| A player who is leaving is not handed to another region; if a plugin teleports them during the quit event, the remaining steps are done at the new position | The player stays in the online list after leaving, or the item on their cursor disappears |
| Before a disconnect is handled, the player is always confirmed to still be in this region. If a plugin kicks a player and teleports them away at the same time, the region they are in handles it | The disconnect is only half done, and that name cannot join again until the server restarts |
| While one of an entity's scheduled tasks is waiting, the entity may move to another region. That region does not run the later tasks. They wait until this one is done or for the next tick | When players use `/tp` on each other at the same time, their commands run out of order or the whole server stops |
| After a handler teleports a vehicle or another entity away, it is no longer destroyed, mounted or interacted with at the old place | The vehicle disappears with its items, or the items are duplicated |
| After a hopper minecart is teleported, a plugin's existing `HopperMinecart` object reads and writes its current contents | The plugin reads and writes the old inventory that was left behind |
| When a plugin that supports region threading teleports an entity other than a player in an event, the current action finishes first (`travel.after-events`) | Shearing a sheep or a mooshroom, or picking up a fish with a bucket, gives the item and also keeps the untouched entity. Dyeing, feeding, armor stands and item frames use up the item without any effect |
| A player without a connection cannot ride anything | The whole server stops when a plugin makes a player ride a boat in a login event. This also happens on Paper |
| Advancements, default permissions, boss bar viewers and plugin inventories can be accessed at the same time | Several regions modify the same data at the same time |
| Queued plugins get the token before changing the world, and blocks and entities are checked again after waiting | A plugin interrupts an action halfway through, or overwrites a block that was just changed |
| Steps of loading and unloading a chunk that notify plugins get the token before they start and return it as soon as they are done; notices to plugins that an entity has left are sent once the whole batch is unloaded | When a plugin asks for the same chunk at that moment, two regions wait for each other and the server hangs |
| When a queued plugin uses `getChunkAtAsync` for a chunk that is already loaded, the request finishes at once, as on Paper | If the plugin then waits for the result, two regions wait for each other and the server hangs |
| When a plugin searches an area as large as a whole world, the existing regions are walked instead | The server runs out of memory |
| Before changing the state of the token or of a shared inventory, the server checks that enough stack is left, in case a plugin keeps calling itself; the checks in other places depend on `crash-protection.reserve-stack` | The token is never handed back, and the whole server stalls |
| When the server itself searches an area for entities, the part outside the current region is skipped | It reads entities that another region is modifying, or two regions write to the same cache at the same time |
| Raids skip places in other regions when they choose where to appear | Raiders appear in another region, and two regions change the same data at the same time |
| When a raider dies, loads or is hurt in another region, the region that owns the raid center updates the raider list, at most 1 tick later | Two regions change the same list at the same time: the raid shows 1 raider remaining with none left and does not start the next wave, or the whole server stops |
| When another region completes an advancement or adds to a statistic for a player who has left, for example after curing a villager, breeding, or a mob picking up an item they threw, the player's own tick checks it and gives the reward, usually 1 tick later | Two regions change the player's advancements, inventory and experience at the same time: rewards are lost, or the player is disconnected |
| When the ender dragon or a creaking is in another region, the region that owns it applies the effect of a destroyed crystal or creaking heart. A vex that reads the evoker in another region does not clear the evoker's target | Changing a mob in another region: a half-removed creaking stays behind, or the evoker keeps losing its target |
| Before an item despawns, a projectile hits, animals breed or drop an item by themselves (such as laying an egg), or a trial spawner ejects its reward, the server first waits until plugins can be notified and checks that the entity or block is still there | Another plugin removed it during the wait and the result is produced anyway, for example extra experience or offspring |
| A region, entity or global scheduler task of a queued plugin only counts as started once it is its turn, and can be cancelled until then. Entity tasks check again that the entity still exists | A cancelled task runs anyway, or a task runs on an entity that has already been removed |
| Finding out which structure a position belongs to does not require owning the chunk where the structure starts | After a world is reopened from disk, the server may stop when players come near a structure |
| An entity that no longer belongs to the current region is not deleted when an error occurs | Two regions change the same entity at once |
| When a handler teleports a player away and the core then moves them back into the original region, a full teleport between regions is done. Getting out of or into bed no longer moves them back | Two pieces of code call each other endlessly and the whole server stops |
| When a screen is closed in the middle of a click, for example while trading, crafting or enchanting, the remaining ingredients are returned only after the click is done. Paper returns them right away | The ingredients are returned and the result is handed out as well, which duplicates items |
| When an entity is removed, a copy of its list of viewers is used, and the entity is always taken off the tracking list | The whole server stops when a plugin teleports one of the viewers away in `PlayerUntrackEntityEvent` |
| When an item frame or painting is teleported to another world, the block it is attached to is updated as well, as on Paper | The item frame and the item inside disappear |
| When a plugin calls `spawnAt` with another world on a player who is already in a world, is teleporting or has gone offline, or on an entity that is already in a world, nothing is changed and it returns `false` | The whole server stops |
| Data already saved when a player leaves is not overwritten by later steps | Vehicles and the items in them are lost |
| When container items are read late and their content is damaged in memory, the chunk is no longer saved | The items in the chest are overwritten with nothing |
| The header of a region file is only rewritten after a backup succeeds | When the disk is full, a damaged file is rewritten without a backup, and its chunks cannot be recovered |
| Attribute modifiers can be changed by background threads and regions at the same time | The list changes while it is being read, so the entity fails to tick or gets a wrong value |
| Scoreboards, teams and entity tags can be accessed at the same time | Two regions modify the same data at once, and scores or team members are lost |
| When the server stops, items in the crafting grid go back to the inventory or drop on the ground before saving | Those items disappear |
| When a player cannot take a vehicle along, it is saved with its chunk | The vehicle and the items inside disappear |
| Temporary state is restored when a redstone or screen update fails halfway | Redstone in that region stops working properly |
| After a plugin moves a mob far away directly, the paths and targets it still remembers but can no longer read are cleared | The mob fails on every tick and stays where it is |
| When many players share a world border made by a plugin, players in different regions can start or stop watching it at the same time | Two regions modify the same list at the same time, and some players no longer see changes to the border |
| A mob's goals and potion effects can be added and removed while they are being walked | When another plugin gets its turn halfway through, the mob is deleted or stays stuck in one behaviour |
| When a region-aware plugin waits for a lock during an event and the token is handed over for a moment, the server waits for it to come back before going on | An entity that is being moved disappears from the world |
| While a player logs in, the save keeps the vehicle they were riding and their flying ender pearls until these are back in the world. If a plugin sends the player away in the mount event, the vehicle stays where it was | If the login fails halfway, or a plugin sends the player away, the vehicle, the items in it and the pearls are lost for good |
| Before the save on shutdown, it is decided who keeps a vehicle shared by several players and the mobs that sit on a player; the result is the same as on Paper | The vehicle, the mob and the items inside disappear |
| While the server stops, a thread that has no region can read blocks as well | A plugin that reads a block while it is being disabled fails and skips the rest of its cleanup |
| Before a chunk is read or written, the region file is checked to be still open and is opened again if it is not | When too many files are open and exactly this one is being closed, the chunk cannot be read or saved |

The parts that belong to queueing plugins can be turned off together with `plugins.allow-unsupported`. Ordinary Paper plugins then cannot be loaded, which is the same as Folia.

The three items in [section 8.6](#86-cost) only make taking turns faster. Their results are exactly the same as before, and they have no switch of their own either.

Two more things do not have a switch at the moment: usage statistics are not reported, and updates are not checked for.
