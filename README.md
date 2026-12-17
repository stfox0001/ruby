# Ruby for Minecraft 1.20.x

This branch puts the jars of the branches [`1.20.1`](https://github.com/stfox0001/ruby/tree/1.20.1), [`1.20.2`](https://github.com/stfox0001/ruby/tree/1.20.2) and [`1.20.4`](https://github.com/stfox0001/ruby/tree/1.20.4) together into one jar. The server loads only the part for its own version.

| Minecraft | Loaders |
|---|---|
| 1.20.1 | Forge, Fabric |
| 1.20.2 | Forge, Fabric |
| 1.20.3 | Fabric |
| 1.20.4 | Forge, Fabric |

## Building

You need JDK 21 and [Rust](https://rustup.rs).

1. Check out the three branches into the folders `v1201`, `v1202` and `v1204` of this one.
2. Run `./gradlew oneJar` in each of them. To add the Linux library, pass `-PlinuxLib=<librustcore.so>` in `v1201`.
3. Copy the three jars from their `build/libs` folders into a folder named `base`.
4. Run `./v1201/gradlew -p pack120x pack120x`.

The jar is written to `pack120x/build/libs`.

## License

Ruby is licensed under the [GNU LGPL, version 3](LICENSE).
