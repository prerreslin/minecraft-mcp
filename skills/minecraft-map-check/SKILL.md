---
name: minecraft-map-check
description: Use after changing a Minecraft 1.20.1 map, datapack or resource pack, to check it in the running game through the MCP Bridge mod (reload, scene, walk, look, skip, perf) before calling it done.
---

# Checking a Minecraft map in the real game

Offline checks and renders miss what a player sees. Check in the game, with text tools before pictures.

## Order of work

1. `reload`: read every missing model, texture and datapack error it lists. Fix them first.
2. One `batch` per changed place: start the scene with `{cmd}`, pass timers with `skip` (`until` stops on a condition) instead of real waiting, then `scene`.
3. `walk` from where the player really stands, `to` the goal. It names closed doors, interactions out of reach and invisible footholds.
4. `look` at eye height for what text cannot answer. `solid:true` draws invisible blocks and interactions, `points` names what is under a pixel, `mode:"cut"` shows a section.
5. `look` with `save` on a good state, `compare:"*"` after later changes.
6. Many display entities: `perf` with `points` at the heavy places.

`look` and `perf` need a game client; `scene`, `walk`, `skip` and `batch` also work on a dedicated server.

```json
{"steps": [{"cmd": "function mymap:chapter1"},
           {"tool": "skip", "args": {"until": "if score #step mymap matches 3"}},
           {"tool": "scene"},
           {"tool": "walk", "args": {"to": [26.5, 65, 12.5]}},
           {"tool": "look", "args": {"compare": "*"}}]}
```

## Symptom, cause, fix (1.20.1)

| Symptom | Cause | Fix |
|---|---|---|
| A function does not load, "Only one entity allowed" | `data merge entity @e[...]` can match several | add `limit=1`, or `execute as @e[...] run data merge entity @s ...` |
| Entity is half a block off | `summon` with whole x/z adds 0.5 | write `26.0`, not `26` |
| Pink and black model | an element outside -16..32, or a capital letter in a file name | keep elements in range and raise the display scale; lowercase names only |
| Low FPS near many item displays | `width`/`height` 0 is never culled | set both, lower `view_range`, bake static decor into block models |
| Sky visible through the floor | an invisible bottom slab culls the face of the block below | use a barrier |
| Part of a build is missing | `setblock` outside loaded chunks | widen `forceload` |
| Walking NPC jerks | position and pose arrive at different times | keep the entity still, move it with `transformation` |
| Night is not dark | the test player still has night vision | clear the effect |
