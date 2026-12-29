# NeoPathfinder

Client-side Fabric mod for Minecraft Java Edition 26.2 that plans and executes
vanilla-accurate paths. It builds a coarse route, certifies a tick-by-tick input tape
with a vanilla physics simulator, and replays that tape with normal movement inputs and
configurable rotation handling.

## What is in this build

- `com.nekiplay.neopathfinder.pathing` — the pathing engine:
  - `world/` — live chunk snapshots, immutable section snapshots, terrain journaling,
    optional Baritone `.bcr` chunk cache reuse, terrain stores, and a persistent chunk
    cache under `neopathfinder/cache/terrain-cache`.
  - `coarse/` — coarse graph planner, D* Lite style repair search, value field, and
    movement template library.
  - `actions/`, `physics/`, `rollout/`, `search/` — trajectory search, vanilla movement
    simulator, movement families (walk, climb, swim, dive, fall, jump, bounce, launch),
    certification, and planning hooks.
  - `execution/`, `session/` — session state machine, alignment, tape admission, replay
    cursor, deviation detection, recovery, and plan improvement.
  - `render/` — in-world path, trajectory, trail, and debug visualization.
- `com.lambda` — compatibility layer for config, events, rotation management, mouse grid
  and acceleration handling, interaction leases, and the input mixins.
- `com.nekiplay.neopathfinder.api.PathAPI` — standalone static API for other mods and
  scripts.
- `com.nekiplay.neopathfinder.command.PathCommand` — `/path` client command.
- `com.nekiplay.neopathfinder.pathing.find` — block search and entity following.
- `lua/lib/pathfinder.lua` — LuaJava bridge for NeoScripts, plus `lua/neopath_walk.lua`
  sample script.
- `src/test` — unit tests for rotation math/config, rotation request construction,
  waypoint grouping, session release cleanup, and settings validation.

The old macro, HUD, config UI, and graph editor features are not part of this build.

## Commands

```
/path                              show current state, queued count, target, find status
/path <x> <y> <z>                  walk to coordinates (same as goto)
/path goto <x> <y> <z>             walk to coordinates
/path add <x> <y> <z>              append a waypoint to the queue
/path start                        walk through the queued waypoints in order
/path stop                         stop the current path
/path cancel                       alias for stop
/path clear                        clear the waypoint queue
/path list                         list queued waypoints
/path stats                        show last walk and plan telemetry
/path find <block id>              search for a block and walk to the nearest reachable one
/path config                       show the active settings
/path config reset                 restore the defaults
/path config sprint [on|off]       allow or forbid sprinting (bare: toggle)
/path config food [on|off]         save food: no sprinting and a jump penalty (bare: toggle)
/path config allowclimbing [on|off] allow or forbid climbing
/path config allowswimming [on|off] allow or forbid swimming
/path config allowdiving [on|off]  allow or forbid diving
/path config diveseconds <seconds> maximum diving time
/path config unlimitedair [on|off] ignore air when diving
/path config maxjumpspan <blocks>  maximum jump span, at least 2
/path config allowneojumps [on|off] allow neoforge-style jumps
/path config allowslimebounces [on|off] allow slime block bounces
/path config maxbouncedrop <blocks> maximum safe bounce drop, at least 3
/path config opendoors [on|off]    open doors along the route
/path config closedoors [on|off]   close doors behind the route
/path config avoidfire [on|off]    avoid fire
/path config avoidcacti [on|off]   avoid cacti
/path config sneakonmagma [on|off] sneak on magma blocks
/path config avoidlavaedges [on|off] avoid lava edges
/path config avoidmobs [on|off]    avoid mobs
/path config ignorefalldamage [on|off] ignore fall damage
/path config falldamagelimit <amount> allowed fall damage
/path config goalradius <radius>   goal arrival radius
/path config toucharrival [on|off] accept touching the goal
/path config touchrestradius <radius> resting radius after touch arrival
/path config waypointarrival <STAND_STILL|WALK_THROUGH> (alias: arrival)
/path config frontierticksperblock <ticks> frontier cost per block
/path config horizonrunwayframes <frames> horizon runway length
/path config horizoncommitframes <frames> horizon commit window
/path config coarseexpansionbudget <nodes> coarse search budget
/path config windowexpansionbudget <nodes> window expansion budget
/path config bootstrapdelaymillis <millis> delay before planning starts
/path config threads <n>           rollout threads for path search, 1..64
/path config improverthreads <n>   rollout threads for the plan improver, 1..64
/path config cache [on|off]        reuse Baritone's .bcr chunk cache (bare: toggle)
/path config distance <chunks>     terrain lookup radius in chunks, 1..64
/path config improver [on|off]     keep refining a plan while it executes (bare: toggle)
/path config dumpfailedplans [on|off] dump failed plans to disk
/path config dumpallplans [on|off] dump all plans to disk
/path config maxframes <frames>    maximum trajectory frames
/path config mode <Sync|Lock|Follow>      live rotation mode
/path config turnspeed <deg/tick>  maximum turn speed
/path config turnacceleration <deg/tick²> maximum turn acceleration
/path config turnnoise <degrees>   per-tick turn noise
/path config <turnSpeed> <turnAcceleration> <turnNoise> [Sync|Lock|Follow]
/path preset smooth|human|fast|steady|instant
```

Coordinates accept absolute integers or relative `~` and `~n` tokens. Turn speeds,
accelerations, and noise are in degrees per tick, degrees per tick squared, and degrees
per tick respectively.

## First movement

For a single destination at least 12 horizontal blocks away, the planner can start
a two-block walk while it searches for the full route. The player must be at rest
on clear, level ground and facing within one turn of the opening direction.
The planner simulates the walk and verifies a complete stop before replay.
If the next segment is late, the player waits there. The destination can still
prove unreachable after movement starts.

Short trips, waypoint routes, rehearsals and unsuitable starts use normal planning.

## Chunk navigation workers

Set the JVM argument `-Dneopathfinder.chunkWorkers=4` to choose 0–8 workers.
The default is one worker per four available processors, capped at four.
Zero disables parallel chunk work. Simulation uses a separate pool.

For long cached routes, workers recheck movement edges by chunk. For new
routes spanning 64–512 horizontal blocks, workers can scan terrain near
the direct line while normal chunk routing runs. Only completed bands
are joined. Every proposed transition must pass the movement checks.
A missing or stale band leaves the normal forward search and graph repair
available. The chunk corridor log reports peak concurrent scans, completed
tasks and whether the planner used their proposal.

## Terrain cache

Every client chunk load queues a snapshot, even with no path active. A background
writer saves compressed block states, including water, to the binary cache
under `neopathfinder/cache/terrain-cache/v1/dv<dataVersion>/` and loaded again on later
sessions, so planning can use remembered terrain without waiting for a live chunk copy.

- Singleplayer worlds use `singleplayer/<save>-<seed>/<dimension>_y<minY>_h<height>/`.
- Servers use `servers/<address-hash>/<world>/<dimension>_y<minY>_h<height>/spawn-x<X>-z<Z>-<terrain>/`.
  Realms use the same structure under `realms/`. The world folder records the seed,
  flat flag, and sea level from login or respawn. The first server position selects
  the spawn chunk. Its block types distinguish different maps at the same coordinates.
  Changes to lighting, entities, or block properties such as redstone power do not affect the folder.
- Early chunks wait for the spawn chunk. Walking, teleports, and movement corrections
  keep the selected folder until the next login or respawn. Each folder has its own
  terrain and learned routes. Previous shared multiplayer caches are ignored.
  The first time an old cache is found, the mod displays one local chat notice.
  The old files remain on disk. Singleplayer caches are unchanged.
- Chunk files are region files with a small binary index and compressed section payloads.
- A parked journey also keeps its latest certified trajectory, so an identical follow-up
  request can start immediately while normal live planning continues in the background.
- Live chunks take priority. Block updates queue a fresh copy once per dirty chunk.
  The client budgets 2 ms per tick for copies and captures pending changes on unload.
  Each cache keeps up to 256 recent snapshots in memory and 512 MiB on disk.
  The Baritone cache toggle only controls imports from Baritone.

## Rotation modes and profiles

- `Sync` sends the path rotation to the server while leaving the real camera where the
  player put it. Client movement uses the same rotation the packet carries.
- `Lock` moves the real camera with the path while keeping the silent body pass, so
  movement physics and server prediction stay consistent.
- `/path config mode Follow` turns the camera in the direction of horizontal travel
  at the configured turn speed. You keep control of pitch. Use `/path config mode Sync`
  to return to the default free camera.
- `Silent` is rejected by the pathing API because it cannot steer movement.

Built-in profiles:

- `smooth` / `human` — 40°/tick, 80°/tick², 2.5° noise (default)
- `fast` / `steady` — 70°/tick, 140°/tick², 1.0° noise
- `instant` — 180°/tick, 360°/tick², no noise

## API

```java
import com.nekiplay.neopathfinder.api.PathAPI;

// single destination
PathAPI.goTo(new BlockPos(100, 70, -20));

// or several waypoints in one run
PathAPI.addWaypoint(100, 70, -20);
PathAPI.addWaypoint(120, 70, -20);
PathAPI.start();

PathAPI.isRunning();          // queue or session active
PathAPI.isPathing();          // tape currently being executed
PathAPI.hasWaypoints();
PathAPI.getWaypoints();       // List<BlockPos>, traversal order
PathAPI.getCurrentTarget();   // published goal, or last queued waypoint, or null
PathAPI.getCurrentPosition(); // player's current feet BlockPos, or null
PathAPI.getState();           // Idle / Settling / Planning / Rehearsing / Aligning / Executing / Complete / Failed
PathAPI.getTelemetry();       // Telemetry snapshot (published path, deviation, trail, ...)
PathAPI.getFindStatus();

PathAPI.setSprintAllowed(false);
PathAPI.setSaveFood(false);
PathAPI.setOpenDoors(true);
PathAPI.setCloseDoors(true);
PathAPI.setRotationMode("Lock"); // Sync | Lock, applies live to the active path
PathAPI.setRotationProfile(40.0, 80.0, 2.5, "Sync"); // deg/tick, deg/tick², noise, mode
PathAPI.setTurnSpeed(40.0);
PathAPI.setTurnAcceleration(80.0);
PathAPI.setTurnNoise(2.5);

PathAPI.onFinish(() -> { });  // fired once when the whole queue completes
PathAPI.onFail(() -> { });    // fired once when a search or segment fails
PathAPI.stop("reason");
```

Settings apply live: changing them while a path is being planned or followed updates the
active session (rotation mode and turn limits immediately, other settings by replanning).
Invalid settings throw `IllegalArgumentException` at the boundary. Methods are safe to
call off the client thread; they re-dispatch onto it. A deliberate `stop()` does not fire
either completion callback.

Other exposed knobs include climbing, swimming, diving, air, jump span, Neo jumps, slime
bounces, hazards, fall damage, goal and touch arrival radii, waypoint arrival mode,
horizon and expansion budgets, planner/improver threads, terrain cache, search distance,
plan dumps, and frame limit. Every getter/setter pair is listed in `PathAPI.java`.

## Lua scripting (NeoScripts)

`lua/lib/pathfinder.lua` reaches the same API through LuaJava reflection, so no Java
bindings are needed. NeoScripts resolves the Minecraft class names itself.

Install:

```
config/neoscripts/scripts/lib/pathfinder.lua
config/neoscripts/scripts/neopath_walk.lua
```

Usage:

```lua
local pf = require("pathfinder")

pf.on_finish(function() pf.log("done") end)
pf.on_fail(function() pf.log("no path: " .. tostring(pf.failure_reason())) end)
pf.go(-300, -61, -83)          -- go / add_waypoint / start / stop / clear

pf.is_running()
pf.is_pathing()
pf.state()
pf.pos()
pf.target()
pf.waypoints()
pf.telemetry()                 -- max_deviation, adopted, recoveries, trail, published, ...
pf.set_sprint(false)
pf.set_save_food(false)
pf.set_open_doors(true)
pf.set_rotation_mode("Lock")
pf.set_rotation_profile(40, 80, 2.5, "Sync")
pf.get_rotation_profile()      -- {turnSpeed, turnAcceleration, turnNoise, mode}
pf.set_planner_threads(4)
pf.set_improver_threads(8)
pf.set_baritone_cache(true)
pf.set_search_distance(8)
pf.set_live_improver(true)
pf.get_planning_settings()
pf.on_tick(function() end)
pf.on_unload(function() end)
pf.bind("net.minecraft.core.BlockPos")
```

Every Java call in this LuaJ build takes an explicit `self`, so use `:` for bound Java
classes, including static methods (`API:goTo(...)`, `Minecraft:getInstance()`). NeoScripts'
own modules (`player`, `world`) keep the dot form.

## Build and test

```
./gradlew build
./gradlew test
```

- JDK 25 toolchain, Gradle wrapper 9.6.0, Fabric Loom plugin 1.17.11, Kotlin 2.4.0,
  Minecraft 26.2, Fabric Loader 0.19.3, Fabric API 0.152.0.
- `gradle/gradle-daemon-jvm.properties` pins the Gradle daemon toolchain to 25. On machines
  without JDK 25 the toolchain resolver downloads it or the property can be changed.
- `src/test` runs JUnit tests against pure engine logic. There is no in-game oracle test
  harness yet.

## Profile coarse planning

```sh
NEOPATH_PROFILE_RUNS=6 ./gradlew test --rerun --tests '*CoarsePlannerTest' --info
```

The test plans an 8-block route and repeats a 256-block route on flat terrain.
Each run creates a planner and verifies that a second repair needs no expansions.
The test logs repair time, route extraction time, nodes per second and total JVM
heap usage. Compare warm runs on the same machine. These measurements exclude
terrain capture and trajectory execution.

## Known limitations

- Vanilla physics constants live in `src/main/kotlin/com/nekiplay/neopathfinder/pathing/physics/Vanilla.kt`
  rather than being read from the runtime; they should be extracted from the 26.2 runtime
  where feasible.
- Terrain derivation on planner threads uses client-thread copies of chunk sections rather
  than live chunk storage. Snapshot requests are batched per 3x3 chunk neighborhood and
  cached with invalidation on block changes and chunk reloads, so a client thread stall can
  still delay a live snapshot request until its timeout. Cached disk chunks can serve
  unloaded areas as remembered terrain. Lobbies with identical metadata, spawn chunk
  coordinates, and spawn terrain still share a cache. Changes to spawn terrain or a
  different login location can create another folder. Baritone imports follow Baritone's
  own server and dimension layout.
- The mod packages no oracle/replay regression suite for full path planning; only the pure
  logic unit tests and dev-client smoke checks are present.

## Credits

Original Mighty Miner mod by Tama, Osama, Nima0908, Mr. Shadow, Nathan, JellyLab.
Pathfinder logic follows Baritone's approach. Updates by GrishMahat, NorySight, ItNory.
