# Ruby

Ruby is a mod for Forge and Fabric that brings Folia-style logic to Minecraft servers: it splits the world into regions and runs them on several CPU cores.

## About

When many people play a large modpack together, exploring new land and large numbers of mobs often make the game lag for everyone. A player fighting mobs far away or building machines can suddenly be hit by lag caused by someone else. Ruby was made to solve this kind of problem.

## How It Works

Ruby splits the world into regions that tick on separate threads. Players who are far apart are in different regions, each running on its own thread. In a region with many mobs, some of the work is shared with other cores as well.

When one region gets busy, the other regions are affected much less than before, and a player exploring new land no longer freezes the whole server.

![Two regions on the same server at the same moment: the home base runs at 20 TPS while a region with 1,100 entities runs at 4.7 TPS](docs/region-isolation.png)

## Installation

Ruby is meant for multiplayer servers; in single player the difference is small.

- Install it **on the server only**.
- Players do **not** need to install it.

## Compatibility

Ruby has been tested with over 1,000 mods and several large modpacks. The problems we found were fixed. If something breaks with Ruby installed, please report it.

## Supported Versions

| Minecraft | Loader |
|---|---|
| 1.21 – 1.21.11 | Fabric/NeoForge |
| 1.20.6 | Fabric/Forge |
| 1.20.5 | Fabric |
| 1.20 – 1.20.4 | Fabric/Forge |

## Issues

Please open an issue on [GitHub](https://github.com/stfox0001/ruby/issues) and include the output of `/ruby report`.

## Credits

- [Folia](https://github.com/PaperMC/Folia), for the idea of splitting the server into regions.

## Source Branches

| Minecraft | Loaders | Java | Branch |
|---|---|---|---|
| 1.21.11 | NeoForge, Fabric | 21 | [`1.21.11`](https://github.com/stfox0001/ruby/tree/1.21.11) |
| 1.21.9, 1.21.10 | NeoForge, Fabric | 21 | [`1.21.10`](https://github.com/stfox0001/ruby/tree/1.21.10) |
| 1.21.6 to 1.21.8 | NeoForge, Fabric | 21 | [`1.21.8`](https://github.com/stfox0001/ruby/tree/1.21.8) |
| 1.21.5 | NeoForge, Fabric | 21 | [`1.21.5`](https://github.com/stfox0001/ruby/tree/1.21.5) |
| 1.21.2 to 1.21.4 | NeoForge, Fabric | 21 | [`1.21.4`](https://github.com/stfox0001/ruby/tree/1.21.4) |
| 1.21, 1.21.1 | NeoForge, Fabric | 21 | [`1.21.1`](https://github.com/stfox0001/ruby/tree/1.21.1) |
| 1.20.6 | Forge, Fabric | 21 | [`1.20.6`](https://github.com/stfox0001/ruby/tree/1.20.6) |
| 1.20.5 | Fabric | 21 | [`1.20.6`](https://github.com/stfox0001/ruby/tree/1.20.6) |
| 1.20.3, 1.20.4 | Forge, Fabric | 17 | [`1.20.4`](https://github.com/stfox0001/ruby/tree/1.20.4) |
| 1.20.2 | Forge, Fabric | 17 | [`1.20.2`](https://github.com/stfox0001/ruby/tree/1.20.2) |
| 1.20, 1.20.1 | Forge, Fabric | 17 | [`1.20.1`](https://github.com/stfox0001/ruby/tree/1.20.1) |

There is one jar for each series: branch [`1.20.x`](https://github.com/stfox0001/ruby/tree/1.20.x) puts the 1.20 jars together, and branch [`1.21.x`](https://github.com/stfox0001/ruby/tree/1.21.x) the 1.21 jars. The server loads only the part for its own version.

This branch is for Minecraft 1.21.9 and 1.21.10.

## Building

You need JDK 21 and [Rust](https://rustup.rs).

```
./gradlew build
```

The jar for NeoForge and Fabric is written to `build/libs`. It contains the Rust library for the system you build on. To add the library of the other system, build it there and pass `-PlinuxLib=<librustcore.so>` or `-PwindowsLib=<rustcore.dll>`.

`./gradlew :core:modelTest` runs the model tests, which do not need the game.

## License

Ruby is licensed under the [GNU LGPL, version 3](LICENSE).
