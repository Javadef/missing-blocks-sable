# Missing Blocks for Sable

Keeps Sable / Create: Simulated / Create: Aeronautics ships matching their schematic: it stops redstone parts from
popping off during assembly, shows what is missing, and puts it back, settings and all.

An unofficial add-on, not affiliated with the authors of Sable, Simulated, Aeronautics or Create.

## What it does

- **Prevents losses.** Sable moves a structure one block at a time. If a block updates its neighbours during the move,
  comparators, redstone links, repeaters and similar parts can look for a support that is not there and pop off. This
  mod holds those updates back until every block is in place.
- **Marks what is missing.** Anything lost is listed in chat and shown as a see-through red box with a ghost of the
  block, visible through walls, until the right block is back.
- **Fixes a ship from its schematic.** Missing blocks, wrong blocks, the way blocks face, copycat materials, belts,
  super glue, and block settings (steam engine direction, speed controller targets, mechanical arm targets, chain
  conveyor links, link frequencies, levers and latches). Chests, vaults, tanks and cauldrons keep what's in them.
- **Shows how the ship is doing.** Blaze burners (lit, out of fuel, creative) and boilers (heat, water, engines).
- **Rebuilds ships that were placed turned.** Some Create parts remember compass directions, so a schematic pasted
  rotated runs parts of its machinery backwards (speed controllers, and chain drives that bend between an upright and
  a sideways axle). `rebuild` puts the blocks back the way the schematic was saved, keeps your storage, and turns the
  ship so it stays exactly where it was.

## Commands

Stand on your ship. The matching schematic is found by itself (your uploads first); add a name to pick another.

| Command | Effect |
|---|---|
| `/mb check` | Show what's wrong, and how the burners and boiler are doing |
| `/mb fix` | Make the ship match its schematic 1:1 (keeps storage; uses your items, free in creative) |
| `/mb rebuild` | For a ship placed turned around: shows what would happen; `/mb rebuild confirm` does it. No undo: back up first |
| `/mb undo` | Undo the last fix |

`/mb fix mothership` uses a named schematic. The full set of older commands (saves, list, clear, reset, export) is
still there under `/missingblocks`.

`fix` needs the items unless you are in creative. `rebuild`, `reset` and `export` are for operators or creative mode.

## Requirements

- Minecraft 1.21.1, NeoForge 21.1
- Sable 2.0.6 or newer; Create 6.0.10 for the Create features

Install it on the server (or the singleplayer client) for the fixes. Players also need it to see the markers.

## Limitations

- Only tested with Sable 2.0.6, Create 6.0.10, Create: Aeronautics 1.3.3 and Copycats+ 3.0.11. Back up your world,
  above all before `rebuild`.
- Fuel and items in transit are not restored; blaze burners have to be fuelled again.
- After a `rebuild`, a ship that is still cold can break a belt or two where speed controller lines meet the slow
  drive; start it and run `/mb fix` again.

## Building

`build.sh` (Git Bash on Windows, JDK 21) compiles against the game files of a Modrinth App instance named `Create+`
with NeoForge 21.1.268, Sable 2.0.6 and Create 6.0.10. Adjust the paths in the script for another setup.

## License

MIT
