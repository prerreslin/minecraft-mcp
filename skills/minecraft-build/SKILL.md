---
name: minecraft-build
description: Use when the user asks to build, edit or decorate something in a running Minecraft 1.20.1 world through the MCP Bridge mod (tools build, view, terrain, find_blocks, undo).
---

# Building in Minecraft through MCP Bridge

The tools answer only while a world with the mod is open. No answer on `http://127.0.0.1:25599/mcp`: ask the user to open the world.

## Order of work

1. `get_players`: where the player stands and looks. No place named: build in front of them, not on top of them.
2. `terrain` for the site, `get_blocks` on a small box if something is already there. Never clear or overwrite an existing build without asking.
3. `find_blocks` for every modded id and every block whose states you are not sure of. Never guess ids.
4. `build`, large shapes first (`fill`, `cylinder`, `cone`, `ellipsoid`), details after. Coordinates are relative to `origin`. One call is one `undo` step, so split a big build into meaningful parts.
5. `view` from a diagonal, then a smaller box that cuts the roof off to see the inside.
6. With a game client, `look` at windows, doors and corners from eye height. A general view hides mistakes there.
7. `walk` from the entrance: every room must be reachable.

## Rules

- `build` over a chest empties it. `undo` brings the contents back.
- `run_command` cannot be undone. Use `build` for blocks.
- Sand does not fall and water does not flow until the next block update.
- Unloaded chunks are refused: ask the player to come closer.
- Limits: 250,000 blocks per `build`, 100,000 per `get_blocks`, 2,000,000 per `view`, 30 `undo` steps.
- Pictures cost about width*height/750 tokens. Keep the default size, zoom by shrinking the box.

## Example

```json
{"origin": [100, 64, 200],
 "palette": {"W": "stone_bricks*5|cracked_stone_bricks", "G": "glass_pane"},
 "ops": ["fill W 0 0 0 8 5 8 hollow", "fill G 3 2 0 5 3 0", "fill . 4 1 8 4 2 8",
         "set oak_door[facing=north,half=lower] 4 1 8", "set oak_door[facing=north,half=upper] 4 2 8"]}
```
