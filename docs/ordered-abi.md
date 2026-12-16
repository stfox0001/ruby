# Ordered parallel: native batch ABI, version 1 (frozen)

Owner: part B. Readers: part A (slab use side, read sets) and part C (window, helpers). Plan: `docs/ordered-parallel.md`.
A change needs all three parts to agree and is committed on branch `ordered-parallel` first; then `LOOK_ABI` rises.

All values little-endian, natural alignment, addresses are native (`Unsafe.allocateMemory`) and stay valid until the owner's
`Ordered.loopEnd` (frees of section copies are deferred while a batch of an older `BlockEpoch` is in flight).

## Calls (`rustcore.NativeLib`, shared by the Forge and Fabric copies)

```java
public static native long lookAbi();                                   // returns LOOK_ABI = 0x4F52_4401 (version 1)
public static native int  look(long batch, long states, int statesLength);
```

- `states`, `statesLength`: the PathTable state flags, the same arguments `NativeLib.path` gets.
- Return: 0 when the header was valid (each item then has its own status), or a negative batch status:
  -1 bad magic, -2 bad version, -3 too many items, -4 an item kind is unknown.
- The call reads only native memory. It never calls back into Java, never loads chunks, takes no lock and draws no random number.
  It may run on any thread at the same time as other `look` and `path` calls (per-thread scratch, as `path.rs`).

## Batch header (32 bytes)

| Offset | Type | Field |
|---|---|---|
| 0 | u32 | magic `0x4C4F4F4B` ("LOOK") |
| 4 | u32 | version = 1 |
| 8 | u32 | item count, at most 32 |
| 12 | u32 | reserved, 0 |
| 16 | u64 | address of the first item; items follow each other, each starting on 8 bytes |
| 24 | u64 | reserved, 0 |

## Item header (16 bytes, then the kind's body)

| Offset | Type | Field |
|---|---|---|
| 0 | u32 | kind: 1 SLAB, 2 PATH |
| 4 | i32 | status, written by Rust: 0 OK, 1 MISSING (a section has no current copy), 2 TOO_BIG, 3 JAVA (Rust has no answer), -1 not run |
| 8 | u32 | size of the whole item in bytes (header + body), a multiple of 8 |
| 12 | u32 | reserved, 0 |

## SLAB body

| Offset | Type | Field |
|---|---|---|
| 0 | i32 x3 | x0, y0, z0: lowest corner, block coordinates |
| 12 | u8 x3 | sx, sy, sz: size in cells, each 1..8 |
| 15 | u8 | reserved |
| 16 | i32 x2 | first chunk x, z of the column list |
| 24 | u32 x2 | column list width (x), depth (z), each 1..2 |
| 32 | i32 | min build height of the level (as `Request.min_y`) |
| 36 | i32 | section count of the level |
| 40 | u64 | address of the column list: width x depth u64, entry `i * depth + j`, 0 = no loaded chunk (as `PathSearch.columns`) |
| 48 | u64 | address of the output states: `sx*sy*sz` u16 PathTable ids, index `((y-y0)*sz + (z-z0))*sx + (x-x0)` (= `Slab.states()`) |
| 56 | u64 | address of the read set output (below) |
| 64 | u32 | PathTable generation the owner saw at gather time |
| 68 | u32 | reserved |

A position whose column entry is 0, or whose section copy is missing or out of date, makes the item MISSING; no partial slab is
used.

## PATH body

| Offset | Type | Field |
|---|---|---|
| 0 | u64 | address of the request, written by `PathRequest`: 400 bytes (`Request` in `path.rs`, 1.20.1), or 424 bytes starting with `HEADER_1211` (`Request1211`, 1.21.1 rules) |
| 8 | u64 | address of the column list (as `NativeLib.path`) |
| 16 | u32 | column list length |
| 20 | u32 | reserved |
| 24 | u64 | address of the node output (as `NativeLib.path` `out`) |
| 32 | u64 | address of the read output (as `NativeLib.path` `reads`, 8-byte count then 16-byte `Read`) |
| 40 | i32 | answer, written by Rust: what `NativeLib.path` would return |
| 44 | u32 | reserved |

## Read set output of a SLAB item

| Offset | Type | Field |
|---|---|---|
| 0 | u32 | count, at most 16 (more: status TOO_BIG) |
| 4 | u32 | reserved |
| 8 | 16 bytes x count | u64 address of the native `Section` copy, u64 its `version` |

Order inside Rust: load `version` with Acquire **before** reading any state of that section; the Java writer stores the state and
then the version (Release), so a state written after the read is seen as a changed version. `ReadSet.add(copyAddress, version)`
takes these pairs; `ReadSet.valid` reads `version` at offset 0 of each copy again.

## Notes on v1 from the implementation (part B, no layout change)

Nothing above moved; these say what the code does where the table left it open.

- Return of `look`: -1 also when `batch` or `states` is 0 or not 8-aligned, or `statesLength < 1`. -4 also when an item is smaller
  than its kind needs or its size is not a multiple of 8. -5 when the batch itself failed (a panic outside an item); items not
  reached then keep status -1. The header and every item are checked before any item runs, so on -1..-4 no output was written
  except item statuses set to -1.
- A path item that panics gets status JAVA and answer -4 (as `NativeLib.path` returns -4); the other items still run.
- A SLAB item checks, per section it touches: column entry not 0, section pointer not 0; at its first use it loads `version` (Acquire),
  then `generation` (offset 8, Acquire), which must equal the body's generation, both before the first state of that section, and
  records the pair. The version comes first because Java marks a copy out of date with generation 0 first and a new version second
  and leaves the changed cell out of the copy: the other order could record the new version over stale cells. (The path search
  opens a section in the same order.) Each section
  appears once in the read set, in the order of first use. A state id not below `statesLength` gives status JAVA.
- A slab with an edge of 1..8 touches at most 2 x 2 columns and 2 sections each, so TOO_BIG cannot happen in v1; the check stays.
- Java side (`LookBatch`): after a run, a slab whose item is not OK keeps the generation 0 that `Slab.prepare` (through
  `ReadSet.clear`) gave it; no PathTable generation is 0, so `ReadSet.valid` with the current table generation is false for it. Only an
  OK slab gets its pairs and the gather-time generation. Readers must look at a slab only after the batch's claim is DONE.
- Measured (`cargo run --release --example look_bench`, this machine, one thread): 32 slabs of 3x5x3 in 6.7 us (210 ns each), 4x5x4
  in 9.9 us (310 ns), 8x8x8 in 43 us (1.3 us). Eight threads at once: 31 M small slabs per second in total.
