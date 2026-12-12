# BBWar

A Minecraft 1.8.9 Forge bot for **Bed Wars (4v4v4v4 by default)**, built on the Duck Dueller framework.
All the duels bots are still included (Sumo, Boxing, Classic, OP, Combo).

## Bed Wars bot

Select **Bed Wars** as *Current Bot* (it's the default) and toggle the bot on: it queues
`/play bedwars_four_four` straight away, and again by itself after every game and after being eliminated
(*Auto Queue*, on by default). If no game has started, it stays put and only queues again after 5 minutes
(4v4v4v4 lobbies can take a while to fill). Every game it:

1. finds the beds on the map (ours is the one nearest our spawn)
2. stands on the generator until it has enough iron (36 by default)
3. walks to the item shop and buys, in order: wool (to 64), a stone sword, a pickaxe, iron armour
   and 2 golden apples (with gold), then shears, a wooden axe, chainmail armour and more wool if
   there's iron left (by name, falling back to Hypixel's default Quick Buy slots)
4. bridges to the nearest enemy bed (sneak bridging, so it doesn't walk off), jumping single
   steps and mining through walls
5. digs through the bed's defence with the right tool (shears for wool, pickaxe for end stone,
   axe for wood) and breaks the bed
6. goes for the next bed, then hunts the remaining players
7. fights any enemy that comes within 6 blocks (eats a golden apple when low) (teammates are recognised by scoreboard team or
   the colour of their leather armour), sneaking near edges
8. after dying: collects a little iron, buys wool and carries on; once eliminated it queues the
   next game

### Settings (Bed Wars category)

| Setting | Default |
|---|---|
| Bed Wars Mode | 4v4v4v4 (also Solos, Doubles, 3v3v3v3) |
| Iron Before Leaving Base | 36 |
| Iron After Respawning | 12 |
| Fight Nearby Enemies | on |

Every decision is written to the debug log (`config/bbwar-debug/`) as `bedwars:` lines.

## Building

GitHub Actions builds the jar on every push to `main` (see *Actions* > the latest run > *BBWar-jar*).

This mod has its own id (`bbwar`), config (`config/bbwar.toml`) and package, so it can be installed
next to Duck Dueller / losermod.
