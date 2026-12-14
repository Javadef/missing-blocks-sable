# Missing Blocks for Sable

Stops Sable / Create: Simulated / Create: Aeronautics contraptions from losing redstone parts when they are
assembled or disassembled, and shows you anything that is missing.

An unofficial add-on, not affiliated with the authors of Sable, Simulated, Aeronautics or Create.

## What it does

- **Prevents losses.** Sable moves a structure one block at a time. If a block updates its neighbours during the move,
  comparators, redstone links, repeaters and similar parts can look for a support that is not there and pop off. This
  mod holds those updates back until every block is in place.
- **Marks what is missing.** Anything still lost is listed in chat and shown as a see-through red box with a ghost of
  the block, visible through walls, until the right block is back.
- **Compares with a saved copy.** Save a finished contraption and check it later, whoever or whatever broke it.

## Commands

| Command | Effect |
|---|---|
| `/missingblocks save` | Save the largest contraption around you (it must be assembled) |
| `/missingblocks check` | Mark everything missing or different from the saved copy |
| `/missingblocks list` | List the current markers |
| `/missingblocks clear` | Remove all markers in this dimension |

Any player can use these commands.

## Requirements

- Minecraft 1.21.1, NeoForge 21.1
- Sable 2.0.6 or newer

Install it on the server (or the singleplayer client) for the fix. Players also need it to see the markers.

## Limitations

- Only block types are compared, not orientation, settings, contents or copycat materials.
- Moving parts count as missing if they are in a different state than when the copy was saved.
- Only tested with Sable 2.0.6, Create 6.0.10 and Create: Aeronautics 1.3.3. Back up your world.

## Building

`build.sh` (Git Bash on Windows, JDK 21) compiles against the game files of a Modrinth App instance named `Create+`
with NeoForge 21.1.268 and Sable 2.0.6. Adjust the paths in the script for another setup.

## License

MIT
