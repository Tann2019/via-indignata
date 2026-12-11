# Via Indignata

Fast travel for [Paper](https://papermc.io) servers, but only along roads you actually built.

Put a sign at each end of a road, walk it once with a Charting Map, and you can hop between the signs.

[![A player charts a road between two signs, travels back along it, then adds a branch to a harbour](docs/film.gif)](https://tann2019.github.io/via-indignata/)

**[Watch the interactive version](https://tann2019.github.io/via-indignata/)**, with a road checker you can click.

## Install

1. Download the jar from [Releases](https://github.com/Tann2019/via-indignata/releases/latest).
2. Put it in your server's `plugins` folder and restart.

It needs Paper 26.3 and Java 25. Players don't install anything.

## How it works

1. **Make a Charting Map.** Craft an empty map with a compass.
2. **Chart the road.** Write each place's name on line 1 of a sign at each end. Holding the map, right-click the first sign, walk the road, and right-click the other sign.
3. **Travel.** Left-click a linked sign and pick a destination. Then you rest for 6 seconds.
4. **Branch off.** Start from a linked sign and finish at a new one. Every sign on the network can now reach it.

Markers only drop where at least 30% of the 5×5 area under you is road: paths, bricks, planks, slabs, stairs, concrete and so on. Grass, dirt and plain stone don't count.

Also worth knowing:

- Walking on a charted road is 40% faster.
- Horses travel with you. Boats and minecarts don't.
- Sneak + right-click a sign with the map to make it **Private** (only you can travel there), make it an **Access point** (opens the travel map but isn't a destination), or unlink it.
- Sneak + right-click the air with the map to travel from where you stand, cut a road, or remove a stretch of it.
- Linked signs survive explosions. Only their owner or an admin can break or rewrite them, or dig out the block they're attached to.
- Only the player who charted a road, or an admin, can cut or remove it.

## Commands

| Command | Who | What it does |
| --- | --- | --- |
| `/via` | everyone | Short help and a link to the guide |
| `/via tutorial` | everyone | Opens the guide book |
| `/via stats` | everyone | How far you've charted and walked |
| `/via info` | everyone | Shows the nearest road network |
| `/via give [player]` | admins | Gives a Charting Map |
| `/via reload` | admins | Reloads `config.yml` |
| `/via save` | admins | Saves the roads now (they also save every 30 seconds) |
| `/via clearall confirm` | admins | Deletes every road and travel sign |

Admins are players with the `via.admin` permission, which ops have by default.

## Settings

Everything is in `plugins/ViaIndignata/config.yml`, with a comment on each setting: which blocks count as road, marker spacing, travel fatigue, road speed, worlds where charting is off, and who can remove roads. Roads are stored in `roads.json` in the same folder.

## Build it yourself

With JDK 25:

```sh
./gradlew build
```

The jar ends up in `build/libs`.

To test a change, set `admin.allow-selftest: true` on a **throwaway** server and run `/via selftest` from the console. It builds a road in the sky, runs the real charting, travel and permission code on it, then clears the blocks away.

## Credits

Inspired by the [Via Romana](https://modrinth.com/mod/via-romana) mod by Rasa Novum, which has far more to it. If you run Fabric, Forge or NeoForge, use that. This is a separate plugin written for Paper and isn't affiliated with it.

Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft.

[MIT licence](LICENSE)
