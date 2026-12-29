# NeoPathfinder Changelog

Earlier entries in this file described the VeinForge macro project and its features,
which are not part of this pathfinder-only build. They have been removed.

## Unreleased

### Build
- Bump the mod version to 1.1.15 for blocked starts and simulation warmup.
- Bump the mod version to 1.1.14 for medium route startup.
- Bump the mod version to 1.1.13 for route recovery and simulation checks.
- Bump the mod version to 1.1.12 for faster route startup and camera follow.
- Bump the mod version to 1.1.11 for lobby cache separation.
- Bump the mod version to 1.1.10 for uphill routing and replay recovery.
- Bump the mod version to 1.1.9 for airborne replay and background graph updates.
- Bump the mod version to 1.1.8 for faster route steering.
- Bump the mod version to 1.1.7 for teleport recovery and bounce physics.
- Bump the mod version to 1.1.6 for route startup recovery.
- Bump the mod version to 1.1.5 for faster steering and collision checks.
- Bump the mod version to 1.1.4 for route recovery and saved chunk crossings.
- Bump the mod version to 1.1.3 for lagback recovery.
- Bump the mod version to 1.1.2 for the descent fix.

### Performance
- Warm up braking and movement certification before the first path command.
- Reject movement segments outside the replay window before looking up terrain costs.
- Avoid copying the full movement history when selecting the next segment.
- Run bounded forward search for routes spanning 17 to 47 blocks.
- Skip finish distance and ancestry checks for previously swept anchors and exhausted sweep budgets.
- Warm the forward search queue and defer duplicate searches on the same terrain snapshot.
- Share decoded disk chunks across workers and repeated searches until replacement or eviction.
- Track footing and expanded cells by packed block position during forward search.
- Reuse identical support and clearance checks across neighboring positions on partial blocks.
- Search beyond narrow corridors on steep climbs and verify longer drops above the goal.
- Check for a shorter local walk before validating a long saved detour between nearby endpoints.
- Interrupt terrain synchronization every 32 positions and reuse sorted movement states.
- Pause graph repair while a journey is parked. Resume from the next command with queued terrain changes.
- Read cached sections during replay checks without deriving terrain on the client thread.
- Warm up saved-route validation and steering on synthetic terrain.
- Replay the saved lobby route from the latest 26.2 start through first certified movement.
- Avoid duplicate saved-route checks during startup. Log library and validation times.
- Skip moves that cannot improve steering back onto a provisional route.
- Benchmark a fresh route from the second lobby start without saved hints.
- Start on a verified section of a saved walk while distant terrain loads.
- Recheck late route hints after one tick before retrying forward search.
- Benchmark first certified movement after a missed lookup with the graph worker blocked.
- Yield during long graph repairs and interrupt outdated searches after a correction or goal change.
- Benchmark twenty starts on a copy of the offline lobby route and terrain.
- Skip collision margins when nearby blocks stay inside their cells.
- Replay walking and jumping inputs on the offline lobby terrain cache.
- Limit walk style selection to the three segments used for turn detection.
- Skip jump and ledge checks that cannot reach a labeled steering target.
- Benchmark first certified movement from the offline lobby spawn on fresh and learned routes.
- Select the lowest cost verified move for each saved crossing.
- Preserve saved crossings on other floors after local block edits.
- Save directed chunk crossings and recheck routes between nearby starts and goals.
- Prepare static collision sections from passive chunk captures when workers are idle.
- Scan route chunks concurrently and verify connected surface, climb and water paths.
- Validate long saved routes by chunk on a bounded worker pool.
- Defer off-corridor reachability checks during graph repair and retain all detours.
- Widen forward route searches from 8 to 32 blocks before allowing unrestricted detours.
- Check forward route edges when selected and publish only verified transitions.
- Revalidate saved routes across jumps, dives and chunk boundaries before graph setup. (#13)
- Reuse the planned swim exit after an opening walk and certify from the new position. (#13)
- Search backward from elevated goals through jumps and water before graph setup. (#13)
- Benchmark certified movement on cached terrain before and after a speed change. (#13)
- Start long cached routes with a bounded forward search while D* Lite repairs the full graph. (#13)
- Keep compatible route graphs across speed changes and resimulate movement. (#13)
- Limit competing terminal approaches to the shortest verified stop in each sweep.
- Stop in-flight simulations when the planner discards their batch.
- Size rollout batches by movement demand and drop unclaimed work on cancellation. (#11)
- Store up to 64 connected routes per terrain scope and invalidate nearby crossings after edits. (#10)
- Guide long routes through chunk boundaries with a bounded weighted search. (#9)
- Skip queued arrival refreshes already covered by terrain changes.
- Measure terrain invalidation, batch selection, worker completion and result processing.
- Allocate edit buffers on demand and shrink initial frame storage. (#8)
- Skip empty collision sets and horizontal clipping after a flat landing. (#7)
- Skip blocked jump presses and retain delayed launches and water movement. (#6)
- Reuse identical inputs up to the first divergence or interaction. (#5)
- Provide first guidance across flat ground while D* Lite computes alternatives. (#4)
- Allow six-tick grounded starts and refill movement as the runway shrinks. (#3)
- Log first input, displacement, batch and certification times, frame reuse and JVM collection time. (#2)
- Retry early movement candidates when the search passes the publication cap. (#1)
- Skip unreachable launch windows and losing jump candidates before simulating their arcs.
- Keep up to 256 recent chunks in memory per terrain cache.

### Fixes
- Retry short failed searches when the opening moves collide with terrain.
- Retry long routes with fresh guidance when simulation drains before its first expansion.
- Add Follow rotation mode to turn the camera along movement while preserving pitch.
- Show one local chat warning when an old multiplayer cache is found.
- Separate multiplayer terrain and routes by spawn chunk and block layout. Ignore old shared caches.
- Stop live refinement when a partial walk runs out of inputs or rejects the complete route.
- Keep replaying across tiny airborne column changes when both movement samples and feet are in known air.
- Refresh incomplete routes from a changed start when the goal becomes visible.
- Match 26.2 landing speed on slime and beds and prevent rebounds at rest.
- Ignore stale client chunk slots after teleport so they cannot hide cached terrain.
- Test that a saved route cannot bypass a missing or blocked destination.
- Show progress after 1.5 seconds of planning and log the first certified path.
- Retry saved and fresh guidance independently while the graph worker is busy.
- Repair short gaps in saved routes and recheck both joins before use.
- Keep empty obstacle updates and transient chunk reads from invalidating startup routes.
- Recheck offset drops and jumps before discarding a saved route.
- Reuse route guidance and simulate fresh inputs after speed or step height changes.
- Avoid replanning for airborne rounding across a block boundary.
- Resume from an adjacent walkable block after a server correction while route repair continues.
- Keep moving through drops when a server step height change leaves the next frame unchanged.
- Settings changed through the API, commands, or Lua now apply to a path that is already
  being planned or followed. Rotation mode (Sync/Lock) updates the active rotation request
  on the next tick, and other configuration changes replan the active session instead of
  waiting for the next route.
- Verify short dives through to dry ground with or without sprinting. (#3)
- Ignore collision margins below the world floor while checking query bounds. (#7)
- Require matching movement state and goals before replaying a cached trajectory.
- Reuse freed chunk space and prune old regions during play.
- Close terrain files and release shared caches on disconnect.
- Keep terrain invalidations ordered when the writer is busy. Log cache failures.
- Preserve cached terrain across restarts and region updates.
- Lock rotation mode now reaches rotation requests during replay: `PathingSession.face`
  passes the route's `RotationConfig` to the request builder instead of falling back to
  the builder's `Instant`/`Sync` default.
- Rotation requests are cleared whenever a session is released, including planning
  failures that never acquired a rotation lease. Previously a failed path could leave a
  stale planning yaw active, spoofing server rotation and redirecting manual movement
  until another path or stop cleared it.
- Pathing no longer stays permanently engaged after a path ends. `PathingManager` treats
  only an active session or a parked journey as engaged, resets planning debug state when
  idle, expires parked journeys after 30 seconds, and clears parked journeys and queued
  requests on cancel/disconnect.
- Requests submitted outside a world (no safe client context) are now drained on the
  next client tick instead of being lost forever with `isRouting()` stuck true.
- Removed the per-packet debug trace string formatting from the hot path; it is now gated
  behind `-Dneopathfinder.tracePackets=true`.
- `ServerCorrections` no longer reads live player state from the netty thread. It uses a
  client-thread snapshot for player id, position, rotation, and ground state.
- Planner and rollout threads no longer read live Minecraft chunk sections. `MinecraftTerrainSource`
  copies immutable chunk-section snapshots on the client thread in 3x3 neighborhoods, caches
  them with invalidation on block changes and chunk reloads, and derives sections and chunk
  flags from those copies. Readability checks and chunk iteration use the client-maintained
  admitted and detached sets instead of live chunk storage, and player chunk and view distance
  values are cached on the client thread.
- `PathingSession.telemetry()` no longer allocates a dropped waypoint list on every call.
- Waypoint priming clears the inherited jump flag when starting from a terminal frame.
- `/path` coordinate arguments are validated, which removes the Brigadier ambiguity warnings
  between the subcommands and bare coordinates.
- `PathAPI.setRotationMode(String)` and `setRotationProfile(RotationConfig)` validate their
  inputs at the boundary as well.

### Tests
- Benchmark the full cached flatworld checkpoint route and verify the submerged crossing.
- Measure flat route planning and verify search reuse.
- Cover jump cooldown and landing replay.

### Performance and caching
- Start a verified two-block walk while planning longer routes on level ground.
- Warm sprint movement templates and trajectory search before the first request.
- Log trajectory duration, expansions per second and JVM heap usage at debug level.
- Skip duplicate edge scans for absent destinations.
- Added a persistent per-server, per-world, per-dimension chunk cache in
  `TerrainDiskCache`. Planner snapshots are written asynchronously to compressed binary
  region files and loaded back on later sessions, including for unloaded remembered
  terrain.
- Prewarmed the default move library, stamp layout, bounce index, and a synthetic coarse
  plan at client startup.
- Removed the corner-drift log spam and the default 200 ms bootstrap publication delay.
- Snapshot prewarming now covers the corridor with anisotropic margins and section
  budgets, eliminating client-thread snapshot stalls during terrain setup.
- Restarted planning capture immediately when the player has been at rest since the
  previous tick, and parked the journey on stop so follow-up requests reuse the coarse
  route and terrain snapshots.
- Corridor-filtered frontier anchors to the start-to-goal path area.
- Certified trajectories are cached on a parked journey and reused for identical
  follow-up requests when terrain revision, obstacle cells, configuration, and start
  state match.

### Changes
- Save loaded chunks and block changes even when pathfinding is idle.
- `MixinDeltaTimer` now only caps catch-up ticks while a pathing session is active.
- Removed dead legacy rotation, keybind, strafe, render, tick-watch, and egress classes
  and their mixins (`RotationHandler`, `MotionUpdateEvent`, `AngleUtil`, `KeyBindUtil`,
  `StrafeUtil`, `RenderUtil`, `TickWatch`, `Egress`, `KeyBindingAccessor`,
  `MixinLivingEntity`, and the unused helper classes).
- `RolloutCrew` is now a reusable worker crew. The plan improver creates one crew per
  refinement run instead of spawning and closing rollout threads on every refinement
  step, and waiting for a round parks instead of spinning flat out.
- Removed the unused `keepTicks` and `decayTicks` rotation settings from `RotationConfig`,
  `PathAPI`, and the Lua bridge.
- Updated mixin compatibility level to Java 25 to match the compiled classes.

### Validation and tests
- All numeric `PathAPI` setters now validate finite/positive/non-negative/minimum bounds
  at the API boundary and throw `IllegalArgumentException` with a readable message.
- Added JUnit tests for rotation wrapping, profiles, config validation, mouse velocity,
  rotation request config propagation, waypoint grouping, session release cleanup, and
  settings validation.

### Documentation and metadata
- Rewrote `README.md` to describe the actual `pathing` engine, commands, API, Lua bridge,
  rotation modes, build steps, and known limitations.
- Fixed `fabric.mod.json` license metadata to `LGPL-3.0-only` to match `LICENSE`.
- Removed unused Forge metadata (`mcmod.info`, root `META-INF/MANIFEST.MF`) and unused
  Gradle properties (`loomVersion`, `modmenuVersion`, `shouldRelease`).
