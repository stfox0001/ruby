# Ruby

[English](README.md)

Ruby 是一個優化模組，讓 Minecraft 伺服器能用到不只一個 CPU 核心。它會把每個世界分成幾個區域，距離遠的區域同時運算。

只需要裝在伺服器，玩家不用裝。

## 版本

| Minecraft | 載入器 | Java | 分支 |
|---|---|---|---|
| 1.21.1 | NeoForge、Fabric | 21 | [`1.21.1`](https://github.com/stfox0001/ruby/tree/1.21.1) |
| 1.20.1 | Forge、Fabric | 17 | [`1.20.1`](https://github.com/stfox0001/ruby/tree/1.20.1) |

這個分支是 Minecraft 1.21.1 的版本。

## 編譯

需要 JDK 21 和 [Rust](https://rustup.rs)。

```
./gradlew build
```

NeoForge 和 Fabric 共用的 jar 會放在 `build/libs`，裡面附有你目前作業系統的 Rust 程式庫。要加入另一個系統的程式庫，請先在該系統編好，再加上 `-PlinuxLib=<librustcore.so>` 或 `-PwindowsLib=<rustcore.dll>`。

`./gradlew :core:modelTest` 會執行不需要開遊戲的模型測試。

## 回報問題

請到[問題回報區](https://github.com/stfox0001/ruby/issues)。先在伺服器執行 `/ruby report`，附上產生的 zip 檔和 `latest.log`。

## 授權

Ruby 採用 [GNU LGPL 第 3 版](LICENSE)授權。
