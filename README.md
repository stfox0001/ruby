# Ruby

Ruby is an optimization mod that lets a Minecraft server use more than one CPU core. It splits each world into regions and ticks regions that are far apart at the same time.

The mod is installed on the server only. Players do not need it.

## Versions

| Minecraft | Loaders | Java | Branch |
|---|---|---|---|
| 1.21.1 | NeoForge, Fabric | 21 | [`1.21.1`](https://github.com/stfox0001/ruby/tree/1.21.1) |
| 1.20.4 | Forge, Fabric | 17 | [`1.20.4`](https://github.com/stfox0001/ruby/tree/1.20.4) |
| 1.20.3 | Fabric | 17 | [`1.20.4`](https://github.com/stfox0001/ruby/tree/1.20.4) |
| 1.20.2 | Forge, Fabric | 17 | [`1.20.2`](https://github.com/stfox0001/ruby/tree/1.20.2) |
| 1.20.1 | Forge, Fabric | 17 | [`1.20.1`](https://github.com/stfox0001/ruby/tree/1.20.1) |

One jar covers 1.20.1 to 1.20.4. Branch [`1.20.x`](https://github.com/stfox0001/ruby/tree/1.20.x) puts it together from the jars of the three 1.20 branches.

This branch is for Minecraft 1.20.3 and 1.20.4.

## Building

You need JDK 21 and [Rust](https://rustup.rs).

```
./gradlew build
```

The jar for Forge and Fabric is written to `build/libs`. It contains the Rust library for the system you build on. To add the library of the other system, build it there and pass `-PlinuxLib=<librustcore.so>` or `-PwindowsLib=<rustcore.dll>`.

`./gradlew :core:modelTest` runs the model tests, which do not need the game.

## Reporting issues

Use the [issue tracker](https://github.com/stfox0001/ruby/issues). Run `/ruby report` on the server and attach the zip file it creates, together with your `latest.log`.

## License

Ruby is licensed under the [GNU LGPL, version 3](LICENSE).
