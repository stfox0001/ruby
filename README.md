# Ruby for Minecraft 1.21.x

This branch puts the jars of the 1.21 branches together into one jar. The server loads only the part for its own version.

| Minecraft | Loaders |
|---|---|
| 1.21 to 1.21.11 | NeoForge, Fabric |

Java 21.

## Building

You need JDK 21 and [Rust](https://rustup.rs).

1. Check out the branches [`1.21.1`](https://github.com/stfox0001/ruby/tree/1.21.1), [`1.21.4`](https://github.com/stfox0001/ruby/tree/1.21.4), [`1.21.5`](https://github.com/stfox0001/ruby/tree/1.21.5), [`1.21.8`](https://github.com/stfox0001/ruby/tree/1.21.8), [`1.21.10`](https://github.com/stfox0001/ruby/tree/1.21.10), [`1.21.11`](https://github.com/stfox0001/ruby/tree/1.21.11) into the folders `v1211`, `v1214`, `v1215`, `v1218`, `v12110` and `v12111` of this one.
2. Run `./gradlew build` in each of them. To add the Linux library, pass `-PlinuxLib=<librustcore.so>`.
3. Copy the jars from their `build/libs` folders into a folder named `base21`.
4. Run `./v1211/gradlew -p pack121x pack121x`.

The jar is written to `pack121x/build/libs`.

## License

Ruby is licensed under the [GNU LGPL, version 3](LICENSE).
