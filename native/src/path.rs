//! Ground pathfinding: PathFinder.findPath with WalkNodeEvaluator, line by line, with the same float
//! and double steps, the same heap and the same node hash (two places can share one node).
//!
//! Whatever the tables cannot answer stops the search, and the original Java runs instead.
use std::cell::Cell;
use std::sync::atomic::{AtomicU16, AtomicU32, AtomicU64, AtomicU8, Ordering::Acquire};

/// Path types of 1.20.1 (BlockPathTypes), as in `Request`.
pub const TYPES: usize = 25;
/// Path types of 1.21.1 (PathType): the 1.20.1 list and DANGER_TRAPDOOR, as in `Request1211`.
pub const TYPES_1211: usize = 26;
/// The first eight bytes of a `Request1211`. In a `Request` (1.20.1) the mob's x stands there, which the Java writer of 1.20.1 only
/// sends when it is finite; this is a NaN, so a 1.20.1 request can never be taken for a 1.21.1 one.
pub const HEADER_1211: u64 = 0x7FF4_5255_4259_1211;
pub const OUT_INTS: usize = 11;
/// Longer paths go to Java.
pub const MAX_PATH: usize = 4096;
/// A search that reads more sections goes to Java.
pub const MAX_READS: usize = 4096;
const UNKNOWN: u8 = 255;
/// An adjacent type: no neighbour hook or check answered. Any other type, OPEN included, ends the scan.
const NONE: u8 = 254;

// Ordinals of BlockPathTypes. Java checks them at startup.
const BLOCKED: u8 = 0;
const OPEN: u8 = 1;
const WALKABLE: u8 = 2;
const WALKABLE_DOOR: u8 = 3;
const TRAPDOOR: u8 = 4;
const POWDER_SNOW: u8 = 5;
const DANGER_POWDER_SNOW: u8 = 6;
const FENCE: u8 = 7;
const LAVA: u8 = 8;
const WATER: u8 = 9;
const RAIL: u8 = 11;
const UNPASSABLE_RAIL: u8 = 12;
const DAMAGE_FIRE: u8 = 14;
const DAMAGE_OTHER: u8 = 16;
const DOOR_OPEN: u8 = 17;
const DOOR_WOOD_CLOSED: u8 = 18;
const DOOR_IRON_CLOSED: u8 = 19;
const STICKY_HONEY: u8 = 22;
const DAMAGE_CAUTIOUS: u8 = 24;
/// 1.21.1 only.
const DANGER_TRAPDOOR: u8 = 25;

// How a state collides. Any other number: only Java knows.
const EMPTY: u8 = 0;
const FULL: u8 = 1;
const CUBOID: u8 = 2;
const VOXELS: u8 = 3;
/// The comparison of the original game, without Radium.
const MERGED: u8 = 5;

const LARGE: u8 = 1;
const IS_WATER: u8 = 2;
const FLOOR_UNSAFE: u8 = 4;
const PISTON: u8 = 8;

/// One block state. Written by Java, 40 bytes.
#[repr(C)]
#[derive(Clone, Copy)]
pub struct State {
    pub raw: u8,
    pub adjacent: u8,
    pub collision: u8,
    pub flags: u8,
    pub boxes: u32,
    pub floor: f64,
    /// `boxes` times minX, minY, minZ, maxX, maxY, maxZ. For MERGED see `merged`.
    pub shape: *const [f64; 6],
    pub unused: [u64; 2],
}

impl State {
    /// For MERGED: how many cells the shape has on each axis.
    fn cells(&self) -> [usize; 3] {
        [self.boxes & 255, self.boxes >> 8 & 255, self.boxes >> 16 & 255].map(|n| n as usize)
    }

    /// How many numbers `shape` points to.
    pub fn numbers(&self) -> usize {
        let [x, y, z] = self.cells();
        if self.collision == MERGED { 6 + x + y + z + 3 + x * y } else { 6 * self.boxes as usize }
    }
}

/// IndirectMerger for AND, where the second shape is one box: the cells of the first that share a piece with it.
fn shared(borders: &[f64], offset: f64, b: [f64; 2]) -> u64 {
    const E: f64 = 1.0E-7;
    let mut cells = 0u64;
    let (mut i, mut j) = (0, 0);
    let mut last = f64::NAN;
    // The piece that starts at `last`. It counts when another one starts after it.
    let mut piece: Option<(usize, usize)> = None;
    while i < borders.len() || j < 2 {
        let first = i < borders.len() && (j == 2 || borders[i] + offset < b[j] + E);
        if first {
            i += 1;
            if j == 0 || j == 2 {
                continue;
            }
        } else {
            let outside = i == 0 || i == borders.len();
            j += 1;
            if outside {
                continue;
            }
        }
        let at = if first { borders[i - 1] + offset } else { b[j - 1] };
        if last >= at - E {
            piece = Some((i - 1, j - 1));
            continue;
        }
        if let Some((cell, 0)) = piece {
            if cell + 1 < borders.len() {
                cells |= 1 << cell;
            }
        }
        piece = Some((i - 1, j - 1));
        last = at;
    }
    cells
}

/// Shapes.joinIsNotEmpty(shape.move(c), box, AND). The numbers: the outer corners, the borders of the cells on
/// each axis, and for each x and y the full cells along z as bits.
fn merged(numbers: &[f64], cells: [usize; 3], c: [f64; 3], b: [f64; 6]) -> bool {
    const E: f64 = 1.0E-7;
    let (corners, mut rest) = numbers.split_at(6);
    if (0..3).any(|i| corners[i + 3] + c[i] < b[i] - E || b[i + 3] < corners[i] + c[i] - E) {
        return false;
    }
    let mut hit = [0; 3];
    for i in 0..3 {
        let (borders, after) = rest.split_at(cells[i] + 1);
        hit[i] = shared(borders, c[i], [b[i], b[i + 3]]);
        rest = after;
    }
    (0..cells[0]).filter(|x| hit[0] >> x & 1 != 0)
        .any(|x| (0..cells[1]).any(|y| hit[1] >> y & 1 != 0 && rest[x * cells[1] + y].to_bits() & hit[2] != 0))
}

/// 16 x 16 x 16 state numbers, y first, then z, then x. The server thread may change it while a
/// worker reads. It writes the state first and the version after it, so a search that saw the new
/// state with the old version is recognised and thrown away.
#[repr(C)]
pub struct Section {
    pub version: AtomicU64,
    pub generation: AtomicU32,
    /// Not 0 when a state here may have the flag LARGE or PISTON, so that it also counts beside a box.
    pub wide: AtomicU32,
    pub states: [AtomicU16; 4096],
}

/// Written by Java. The order of the fields is also in PathSearch.java.
#[repr(C)]
#[derive(Clone)]
pub struct Request {
    pub pos: [f64; 3],
    pub bounds: [f64; 6],
    pub malus: [f32; TYPES],
    pub default_malus: [f32; TYPES],
    pub width: f32,
    pub height: f32,
    pub step: f32,
    pub range: f32,
    pub start_malus: f32,
    pub size: [i32; 3],
    pub reach: i32,
    pub limit: i32,
    pub max_fall: i32,
    pub pass_doors: i32,
    pub open_doors: i32,
    pub float: i32,
    pub over_fences: i32,
    pub skip_neighbours: i32,
    pub rail: i32,
    pub min_y: i32,
    pub sections: i32,
    pub chunk: [i32; 2],
    pub chunks: [i32; 2],
    pub start: [i32; 3],
    pub start_type: i32,
    pub target: [i32; 3],
    pub generation: u32,
}

/// The request of 1.21.1, written by the Java of 1.21.1 (PathRequest in mc1211): `HEADER_1211`, then the fields of `Request` with 26
/// path types, then 4 bytes written as 0 and the address of the level's `TypeCache` (0: none). The search itself always runs on this
/// form; a 1.20.1 request is widened first (`widen`).
#[repr(C)]
#[derive(Clone)]
pub struct Request1211 {
    pub header: u64,
    pub pos: [f64; 3],
    pub bounds: [f64; 6],
    pub malus: [f32; TYPES_1211],
    pub default_malus: [f32; TYPES_1211],
    pub width: f32,
    pub height: f32,
    pub step: f32,
    pub range: f32,
    pub start_malus: f32,
    pub size: [i32; 3],
    pub reach: i32,
    pub limit: i32,
    pub max_fall: i32,
    pub pass_doors: i32,
    pub open_doors: i32,
    pub float: i32,
    pub over_fences: i32,
    pub skip_neighbours: i32,
    pub rail: i32,
    pub min_y: i32,
    pub sections: i32,
    pub chunk: [i32; 2],
    pub chunks: [i32; 2],
    pub start: [i32; 3],
    pub start_type: i32,
    pub target: [i32; 3],
    pub generation: u32,
    pub zero: u32,
    /// The `TypeCache` mirror of the PathTypeCache that the original search would use, or 0 (1.20.1, which has no such cache).
    pub cache: u64,
}

const _: () = assert!(std::mem::size_of::<Request>() == 400);
const _: () = assert!(std::mem::size_of::<Request1211>() == 424);

/// Slots of 1.21.1 PathTypeCache (one per ServerLevel, shared by all searches, kept between them).
pub const CACHE_SLOTS: usize = 4096;
/// A slot of `TypeCache` without a type: never filled, or invalidated (the original's null).
pub const CACHE_EMPTY: u8 = 255;

/// A copy of a level's PathTypeCache, kept by Java (PathTypeMirror) on every compute and invalidate: the position (BlockPos.asLong)
/// and the path type ordinal of each slot (`CACHE_EMPTY`: null; 254: a type unknown here). Java writes a slot as: type empty,
/// position, type. Every raw type of the 1.21.1 original goes through this cache, and it is invalidated only by
/// ServerLevel.sendBlockUpdated, so it can hold a type that the block no longer has (pistons, chunks loaded since, setBlock without
/// flag 2). The search reads the block itself; where the cache holds another type for that position the original would use that one,
/// so the search stops and Java runs (`Stop::Java(-6)`).
#[repr(C)]
pub struct TypeCache {
    pub positions: [AtomicU64; CACHE_SLOTS],
    pub kinds: [AtomicU8; CACHE_SLOTS],
}

const _: () = assert!(std::mem::size_of::<TypeCache>() == 36864);

/// BlockPos.asLong
fn block_key(x: i32, y: i32, z: i32) -> u64 {
    (x as u64 & 0x3FF_FFFF) << 38 | (z as u64 & 0x3FF_FFFF) << 12 | (y as u64 & 0xFFF)
}

/// The slot of a position in PathTypeCache: `(int) HashCommon.mix(pos.asLong()) & 4095` (fastutil).
fn cache_slot(key: u64) -> usize {
    let h = key.wrapping_mul(0x9E37_79B9_7F4A_7C15);
    let h = h ^ h >> 32;
    (h ^ h >> 16) as usize & (CACHE_SLOTS - 1)
}

/// A 1.20.1 request in the form the search runs on. The header stays 0, which selects the 1.20.1 rules; the 26th malus (a type that
/// 1.20.1 does not have) is never read under them.
fn widen(q: &Request) -> Request1211 {
    let mut malus = [0.0; TYPES_1211];
    let mut default_malus = [0.0; TYPES_1211];
    malus[..TYPES].copy_from_slice(&q.malus);
    default_malus[..TYPES].copy_from_slice(&q.default_malus);
    Request1211 {
        header: 0,
        pos: q.pos,
        bounds: q.bounds,
        malus,
        default_malus,
        width: q.width,
        height: q.height,
        step: q.step,
        range: q.range,
        start_malus: q.start_malus,
        size: q.size,
        reach: q.reach,
        limit: q.limit,
        max_fall: q.max_fall,
        pass_doors: q.pass_doors,
        open_doors: q.open_doors,
        float: q.float,
        over_fences: q.over_fences,
        skip_neighbours: q.skip_neighbours,
        rail: q.rail,
        min_y: q.min_y,
        sections: q.sections,
        chunk: q.chunk,
        chunks: q.chunks,
        start: q.start,
        start_type: q.start_type,
        target: q.target,
        generation: q.generation,
        zero: 0,
        cache: 0,
    }
}

/// A request as Java left it in memory: 1.20.1 or 1.21.1, told apart by the first eight bytes.
#[derive(Clone, Copy)]
pub enum Wire<'a> {
    V1201(&'a Request),
    V1211(&'a Request1211),
}

impl Wire<'_> {
    /// # Safety
    /// `address` must be 8-aligned and point to a `Request1211` if it starts with `HEADER_1211`, else to a `Request`; it must stay
    /// unchanged while the result is used.
    pub unsafe fn at<'a>(address: *const u8) -> Wire<'a> {
        // SAFETY: both forms are at least 8 bytes long and start with 8 aligned bytes; then the caller's promise.
        unsafe {
            if *(address as *const u64) == HEADER_1211 {
                Wire::V1211(&*(address as *const Request1211))
            } else {
                Wire::V1201(&*(address as *const Request))
            }
        }
    }
}

/// What is read where no chunk is loaded.
static AIR: Section =
    Section { version: AtomicU64::new(0), generation: AtomicU32::new(0), wide: AtomicU32::new(0), states: [const { AtomicU16::new(0) }; 4096] };

/// A section that a search read, and its version at the first read (0: no chunk was loaded there).
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Read {
    pub column: u32,
    pub section: u32,
    pub version: u64,
}

#[derive(Debug, PartialEq, Clone, Copy)]
pub enum Stop {
    /// This section (chunk x, index from the bottom, chunk z) has no current copy.
    Missing(i32, i32, i32),
    /// This state has no table answer. Negative: see the place that returns it.
    Java(i32),
}

#[derive(Clone, Copy)]
struct Node {
    x: i32,
    y: i32,
    z: i32,
    heap: i32,
    g: f32,
    h: f32,
    f: f32,
    from: u32,
    walked: f32,
    malus: f32,
    closed: bool,
    kind: u8,
}
const NOBODY: u32 = u32::MAX;
const KIND_BITS: u32 = 15;

/// Hash map from a number to a small value. Clearing costs nothing, so a thread keeps it.
struct Map<K> {
    slots: Vec<(u32, K, u32)>,
    round: u32,
    used: usize,
}

impl<K: Copy + Eq + Default + Into<u64>> Map<K> {
    fn new() -> Self {
        Map { slots: vec![(0, K::default(), 0); 1 << 13], round: 1, used: 0 }
    }

    fn clear(&mut self) {
        self.used = 0;
        self.round = self.round.wrapping_add(1);
        if self.round == 0 {
            self.slots.fill((0, K::default(), 0));
            self.round = 1;
        }
    }

    /// The slot of the key, or the free one where it belongs.
    #[inline]
    fn slot(&self, key: K) -> usize {
        let mask = self.slots.len() - 1;
        let mut at = (key.into().wrapping_mul(0x9E37_79B9_7F4A_7C15) >> 32) as usize & mask;
        while self.slots[at].0 == self.round && self.slots[at].1 != key {
            at = (at + 1) & mask;
        }
        at
    }

    #[inline]
    fn get(&self, key: K) -> Option<u32> {
        let s = self.slots[self.slot(key)];
        (s.0 == self.round).then_some(s.2)
    }

    fn put(&mut self, key: K, value: u32) {
        if self.used * 2 >= self.slots.len() {
            let bigger = vec![(0, K::default(), 0); self.slots.len() * 2];
            let old = std::mem::replace(&mut self.slots, bigger);
            for s in old.into_iter().filter(|s| s.0 == self.round) {
                let at = self.slot(s.1);
                self.slots[at] = s;
            }
        }
        let at = self.slot(key);
        self.used += (self.slots[at].0 != self.round) as usize;
        self.slots[at] = (self.round, key, value);
    }
}

/// Memory that one thread uses again for each search.
pub struct Scratch {
    nodes: Vec<Node>,
    by_hash: Map<u32>,
    /// May forget: a type can always be found again. Cells side by side are also side by side here.
    kinds: Vec<(u64, u32, u8)>,
    round: u32,
    heap: Vec<u32>,
    /// For each section of the region the copy that this search uses; null before the first read.
    seen: Vec<Cell<*const Section>>,
    versions: Vec<Cell<u64>>,
}

impl Scratch {
    pub fn new() -> Self {
        Scratch { nodes: Vec::new(), by_hash: Map::new(), kinds: vec![(0, 0, 0); 1 << KIND_BITS], round: 0, heap: Vec::new(), seen: Vec::new(), versions: Vec::new() }
    }
}

pub struct World<'a> {
    pub states: &'a [State],
    /// For each chunk (x first, then z) its sections from the bottom, or null where nothing is loaded.
    pub columns: &'a [*const *const Section],
}

struct Search<'a> {
    q: &'a Request1211,
    /// The rules of 1.21.1 (WalkNodeEvaluator as rewritten in 1.20.5). False: those of 1.20.1.
    new_rules: bool,
    w: &'a World<'a>,
    s: &'a mut Scratch,
    target: [i32; 3],
    best: u32,
    best_distance: f32,
}

fn hash(x: i32, y: i32, z: i32) -> u32 {
    let signs = if x < 0 { i32::MIN } else { 0 } | if z < 0 { 0x8000 } else { 0 };
    ((y & 255) | (x & 32767) << 8 | (z & 32767) << 24 | signs) as u32
}

fn distance(a: [i32; 3], b: [i32; 3]) -> f32 {
    let d: [f32; 3] = std::array::from_fn(|i| b[i].wrapping_sub(a[i]) as f32);
    (d[0] * d[0] + d[1] * d[1] + d[2] * d[2]).sqrt()
}

fn manhattan(a: [i32; 3], b: [i32; 3]) -> f32 {
    let d: [f32; 3] = std::array::from_fn(|i| b[i].wrapping_sub(a[i]).wrapping_abs() as f32);
    d[0] + d[1] + d[2]
}

fn partial(kind: u8) -> bool {
    kind == FENCE || kind == DOOR_WOOD_CLOSED || kind == DOOR_IRON_CLOSED
}

impl Search<'_> {
    /// None outside the region, where everything is air. `y` counts from the lowest section.
    #[inline]
    fn section(&self, x: i32, y: i32, z: i32) -> Result<Option<&Section>, Stop> {
        let q = self.q;
        let (cx, cz) = (x - q.chunk[0], z - q.chunk[1]);
        if y < 0 || y >= q.sections || cx < 0 || cx >= q.chunks[0] || cz < 0 || cz >= q.chunks[1] {
            return Ok(None);
        }
        let at = ((cx * q.chunks[1] + cz) * q.sections + y) as usize;
        let mut section = self.s.seen[at].get();
        if section.is_null() {
            section = self.open(at).ok_or(Stop::Missing(x, y, z))?;
        }
        // SAFETY: `open` returned it, and Java keeps every section alive during a search.
        Ok(Some(unsafe { &*section }))
    }

    #[inline]
    fn state_at(&self, x: i32, y: i32, z: i32) -> Result<(u16, &State), Stop> {
        let height = y - self.q.min_y;
        let id = match self.section(x >> 4, height >> 4, z >> 4)? {
            Some(s) => s.states[((height & 15) << 8 | (z & 15) << 4 | (x & 15)) as usize].load(Acquire),
            None => 0,
        };
        match self.w.states.get(id as usize) {
            Some(s) => Ok((id, s)),
            None => Err(Stop::Java(id as i32)),
        }
    }

    #[cold]
    fn open(&self, at: usize) -> Option<*const Section> {
        let sections = self.q.sections as usize;
        let column = self.w.columns[at / sections];
        let section = if column.is_null() {
            &AIR
        } else {
            // SAFETY: Java gives `sections` pointers per column, each null or a Section it keeps alive.
            unsafe { (*column.add(at % sections)).as_ref() }?
        };
        // The version before the generation: Java marks a copy out of date with generation 0 first and a new version
        // second, leaving the changed cell out of it. Read the other way round, a mark between the two loads would give
        // the old generation with the new version, and the stale cells would pass the version check.
        let version = section.version.load(Acquire);
        if !column.is_null() && section.generation.load(Acquire) != self.q.generation {
            return None;
        }
        self.s.versions[at].set(version);
        self.s.seen[at].set(section);
        Some(section)
    }

    #[inline]
    fn raw(&self, x: i32, y: i32, z: i32) -> Result<u8, Stop> {
        let (id, s) = self.state_at(x, y, z)?;
        if s.raw == UNKNOWN {
            return Err(Stop::Java(id as i32));
        }
        self.cached(x, y, z, s.raw)?;
        Ok(s.raw)
    }

    /// PathfindingContext.getPathTypeFromState goes through the level's PathTypeCache (1.21.1): where that holds another type for this
    /// position than its block has now, the original would use the cached one, so Java searches.
    #[inline]
    fn cached(&self, x: i32, y: i32, z: i32, raw: u8) -> Result<(), Stop> {
        if self.q.cache == 0 {
            return Ok(());
        }
        // SAFETY: Java gives the address of a TypeCache that its PathTypeCache keeps alive; it only writes it through atomics.
        let cache = unsafe { &*(self.q.cache as *const TypeCache) };
        let key = block_key(x, y, z);
        let slot = cache_slot(key);
        let first = cache.kinds[slot].load(Acquire);
        if first == CACHE_EMPTY || cache.positions[slot].load(Acquire) != key {
            return Ok(());
        }
        // A slot rewritten while it was read also counts as different.
        if first != raw || cache.kinds[slot].load(Acquire) != first { Err(Stop::Java(-6)) } else { Ok(()) }
    }

    /// getBlockPathType(level, x, y, z). `raw` is the raw type there, `below` the one under it if already known.
    fn single(&self, x: i32, y: i32, z: i32, raw: u8, below: Option<u8>) -> Result<u8, Stop> {
        let mut kind = raw;
        if kind == OPEN && y > self.q.min_y {
            let below = match below {
                Some(below) => below,
                None => self.raw(x, y - 1, z)?,
            };
            kind = match below {
                WALKABLE | OPEN | WATER | LAVA => OPEN,
                DAMAGE_FIRE => DAMAGE_FIRE,
                DAMAGE_OTHER => DAMAGE_OTHER,
                STICKY_HONEY => STICKY_HONEY,
                POWDER_SNOW => DANGER_POWDER_SNOW,
                DAMAGE_CAUTIOUS => DAMAGE_CAUTIOUS,
                // 1.21.1 getPathTypeStatic; 1.20.1 had no such case, a trapdoor below counted as ground.
                TRAPDOOR if self.new_rules => DANGER_TRAPDOOR,
                _ => WALKABLE,
            };
        }
        // 1.20.1 scanned the neighbours of every WALKABLE, a raw one from a mod's hook too. 1.21.1 getPathTypeStatic scans only in the
        // default arm of the switch on the block below (raw OPEN above a non-special block); any other raw type is given back as it is.
        if kind == WALKABLE && self.q.skip_neighbours == 0 && (!self.new_rules || raw == OPEN) {
            for dx in -1..=1 {
                for dy in -1..=1 {
                    for dz in -1..=1 {
                        if dx == 0 && dz == 0 {
                            continue;
                        }
                        let (id, s) = self.state_at(x + dx, y + dy, z + dz)?;
                        self.cached(x + dx, y + dy, z + dz, s.raw)?;
                        match s.adjacent {
                            NONE => {}
                            UNKNOWN => return Err(Stop::Java(id as i32)),
                            danger => return Ok(danger),
                        }
                    }
                }
            }
        }
        Ok(kind)
    }

    fn evaluated(&self, kind: u8) -> u8 {
        let pass = self.q.pass_doors != 0;
        match kind {
            DOOR_WOOD_CLOSED if pass && self.q.open_doors != 0 => WALKABLE_DOOR,
            DOOR_OPEN if !pass => BLOCKED,
            RAIL => self.q.rail as u8,
            _ => kind,
        }
    }

    #[inline]
    fn malus(&self, kind: u8) -> f32 {
        self.q.malus[kind as usize]
    }

    /// getCachedBlockType
    fn kind(&mut self, x: i32, y: i32, z: i32) -> Result<u8, Stop> {
        let key = (x as u64 & 0x3FF_FFFF) << 38 | (z as u64 & 0x3FF_FFFF) << 12 | (y as u64 & 0xFFF);
        let at = ((y & 7) << 12 | (z & 63) << 6 | (x & 63)) as usize;
        let (old, round, kind) = self.s.kinds[at];
        if round == self.s.round && old == key {
            return Ok(kind);
        }
        let kind = self.whole(x, y, z)?;
        self.s.kinds[at] = (key, self.s.round, kind);
        Ok(kind)
    }

    /// getBlockPathType(level, x, y, z, mob): all cells the mob would fill.
    fn whole(&self, x: i32, y: i32, z: i32) -> Result<u8, Stop> {
        let mut found = 0u32;
        let mut first = BLOCKED;
        let size = self.q.size;
        // Only the set and the first cell count, so each column can be read from below.
        for i in 0..size[0] {
            for k in 0..size[2] {
                let mut below = None;
                for j in 0..size[1] {
                    let raw = self.raw(x + i, y + j, z + k)?;
                    let kind = self.evaluated(self.single(x + i, y + j, z + k, raw, below)?);
                    below = Some(raw);
                    if i == 0 && j == 0 && k == 0 {
                        first = kind;
                    }
                    found |= 1 << kind;
                }
            }
        }
        if found & 1 << FENCE != 0 {
            return Ok(FENCE);
        }
        if found & 1 << UNPASSABLE_RAIL != 0 {
            return Ok(UNPASSABLE_RAIL);
        }
        let mut worst = BLOCKED;
        while found != 0 {
            let kind = found.trailing_zeros() as u8;
            found &= found - 1;
            if self.malus(kind) < 0.0 {
                return Ok(kind);
            }
            if self.malus(kind) >= self.malus(worst) {
                worst = kind;
            }
        }
        Ok(if first == OPEN && self.malus(worst) == 0.0 && size[0] <= 1 { OPEN } else { worst })
    }

    /// getFloorLevel
    fn floor(&self, x: i32, y: i32, z: i32) -> Result<f64, Stop> {
        if self.q.float != 0 && self.state_at(x, y, z)?.1.flags & IS_WATER != 0 {
            return Ok(y as f64 + 0.5);
        }
        let (id, s) = self.state_at(x, y - 1, z)?;
        if s.flags & FLOOR_UNSAFE != 0 {
            return Err(Stop::Java(id as i32));
        }
        Ok((y - 1) as f64 + s.floor)
    }

    fn node(&mut self, x: i32, y: i32, z: i32) -> u32 {
        let key = hash(x, y, z);
        if let Some(n) = self.s.by_hash.get(key) {
            return n;
        }
        let n = self.s.nodes.len() as u32;
        self.s.nodes.push(Node {
            x, y, z, heap: -1, g: 0.0, h: 0.0, f: 0.0, from: NOBODY, walked: 0.0, malus: 0.0, closed: false, kind: BLOCKED,
        });
        self.s.by_hash.put(key, n);
        n
    }

    fn at(&self, n: u32) -> Node {
        self.s.nodes[n as usize]
    }

    fn place(&self, n: u32) -> [i32; 3] {
        let n = &self.s.nodes[n as usize];
        [n.x, n.y, n.z]
    }

    /// getNodeAndUpdateCostToMax
    fn cost_to_max(&mut self, x: i32, y: i32, z: i32, kind: u8, malus: f32) -> u32 {
        let n = self.node(x, y, z);
        let node = &mut self.s.nodes[n as usize];
        node.kind = kind;
        if malus > node.malus {
            node.malus = malus;
        }
        n
    }

    /// getBlockedNode
    fn blocked(&mut self, x: i32, y: i32, z: i32) -> u32 {
        let n = self.node(x, y, z);
        let node = &mut self.s.nodes[n as usize];
        node.kind = BLOCKED;
        node.malus = -1.0;
        n
    }

    /// Whether a section in this range has a state that counts outside its own cell.
    fn wide(&self, low: [i32; 3], high: [i32; 3]) -> Result<bool, Stop> {
        let mut wide = 0;
        for x in low[0] >> 4..=high[0] >> 4 {
            for z in low[2] >> 4..=high[2] >> 4 {
                for y in (low[1] - self.q.min_y) >> 4..=(high[1] - self.q.min_y) >> 4 {
                    if let Some(s) = self.section(x, y, z)? {
                        wide |= s.wide.load(Acquire);
                    }
                }
            }
        }
        Ok(wide != 0)
    }

    /// !level.noCollision(mob, box)
    fn collides(&self, b: [f64; 6]) -> Result<bool, Stop> {
        const E: f64 = 1.0E-7;
        // Java treats very thin boxes and boxes beside the world origin in other ways.
        let thick = (0..3).all(|i| b[i + 3] - b[i] > 4.0E-7);
        if !thick || (0..3).all(|i| b[i] > -0.01 && b[i + 3] < 1.01) {
            return Err(Stop::Java(-1));
        }
        let low: [i32; 3] = std::array::from_fn(|i| (b[i] - E).floor() as i32 - 1);
        let high: [i32; 3] = std::array::from_fn(|i| (b[i + 3] + E).floor() as i32 + 1);
        let mut unsure = None;
        // Seldom does anything outside the box count. Then its border of one block need not be read.
        let border = !self.wide(low, high)? as i32;
        for z in low[2] + border..=high[2] - border {
            let edge_z = (z == low[2] || z == high[2]) as u8;
            for y in low[1] + border..=high[1] - border {
                let edge_y = edge_z + (y == low[1] || y == high[1]) as u8;
                for x in low[0] + border..=high[0] - border {
                    let edges = edge_y + (x == low[0] || x == high[0]) as u8;
                    if edges == 3 {
                        continue;
                    }
                    let (id, s) = self.state_at(x, y, z)?;
                    if s.collision == EMPTY || edges == 1 && s.flags & LARGE == 0 || edges == 2 && s.flags & PISTON == 0 {
                        continue;
                    }
                    let c = [x as f64, y as f64, z as f64];
                    let hit = match s.collision {
                        FULL => (0..3).all(|i| b[i] < c[i] + 1.0 && b[i + 3] > c[i]),
                        CUBOID | VOXELS => {
                            // SAFETY: Java wrote `boxes` (at least one) boxes there and never frees them.
                            let shape = unsafe { std::slice::from_raw_parts(s.shape, s.boxes as usize) };
                            if s.collision == CUBOID {
                                shape.iter().any(|v| (0..3).all(|i| v[i] + c[i] < b[i + 3] - E && v[i + 3] + c[i] > b[i] + E))
                            } else {
                                shape.iter().any(|v| (0..3).all(|i| b[i + 3] - E > v[i] + c[i] && b[i] < v[i + 3] + c[i] - E))
                            }
                        }
                        MERGED => {
                            // SAFETY: Java wrote that many numbers there and keeps them during a search.
                            let numbers = unsafe { std::slice::from_raw_parts(s.shape.cast::<f64>(), s.numbers()) };
                            merged(numbers, s.cells(), c, b)
                        }
                        _ => {
                            unsure = Some(id as i32);
                            false
                        }
                    };
                    if hit {
                        return Ok(true);
                    }
                }
            }
        }
        unsure.map_or(Ok(false), |id| Err(Stop::Java(id)))
    }

    /// canReachWithoutCollision
    fn reaches(&self, n: u32) -> Result<bool, Stop> {
        let mut b = self.q.bounds;
        let place = self.place(n);
        let size: [f64; 3] = std::array::from_fn(|i| b[i + 3] - b[i]);
        let mut v: [f64; 3] = std::array::from_fn(|i| place[i] as f64 - self.q.pos[i] + size[i] / 2.0);
        let length = (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).sqrt();
        let steps = (length / ((size[0] + size[1] + size[2]) / 3.0)).ceil() as i32;
        let part = (1.0f32 / steps as f32) as f64;
        v = v.map(|d| d * part);
        for _ in 0..steps {
            for i in 0..3 {
                b[i] += v[i];
                b[i + 3] += v[i];
            }
            if self.collides(b)? {
                return Ok(false);
            }
        }
        Ok(true)
    }

    /// findAcceptedNode. `side` is the x step of the direction, `back` the z step.
    #[allow(clippy::too_many_arguments)]
    fn accepted(&mut self, x: i32, mut y: i32, z: i32, jumps: i32, from_floor: f64, side: i32, back: i32, from_kind: u8) -> Result<Option<u32>, Stop> {
        if self.new_rules {
            return self.accepted_1211(x, y, z, jumps, from_floor, side, back, from_kind);
        }
        let q = self.q;
        if self.floor(x, y, z)? - from_floor > f64::max(1.125, q.step as f64) {
            return Ok(None);
        }
        let mut kind = self.kind(x, y, z)?;
        let mut malus = self.malus(kind);
        let mut node = None;
        if malus >= 0.0 {
            node = Some(self.cost_to_max(x, y, z, kind, malus));
        }
        if let (true, Some(n)) = (partial(from_kind), node) {
            if self.at(n).malus >= 0.0 && !self.reaches(n)? {
                node = None;
            }
        }
        if kind == WALKABLE {
            return Ok(node);
        }
        let no_way = match node {
            Some(n) => self.at(n).malus < 0.0,
            None => true,
        };
        if no_way && jumps > 0 && (kind != FENCE || q.over_fences != 0) && kind != UNPASSABLE_RAIL && kind != TRAPDOOR && kind != POWDER_SNOW {
            node = self.accepted(x, y + 1, z, jumps - 1, from_floor, side, back, from_kind)?;
            if let Some(n) = node {
                if self.jump_blocked(x, y, z, side, back, n)? {
                    node = None;
                }
            }
        }
        if kind == WATER && q.float == 0 {
            if self.kind(x, y - 1, z)? != WATER {
                return Ok(node);
            }
            while y > q.min_y {
                y -= 1;
                kind = self.kind(x, y, z)?;
                if kind != WATER {
                    return Ok(node);
                }
                node = Some(self.cost_to_max(x, y, z, kind, self.malus(kind)));
            }
        }
        if kind == OPEN {
            let mut fallen = 0;
            let top = y;
            while kind == OPEN {
                y -= 1;
                if y < q.min_y {
                    return Ok(Some(self.blocked(x, top, z)));
                }
                if fallen >= q.max_fall {
                    return Ok(Some(self.blocked(x, y, z)));
                }
                fallen += 1;
                kind = self.kind(x, y, z)?;
                malus = self.malus(kind);
                if kind != OPEN && malus >= 0.0 {
                    node = Some(self.cost_to_max(x, y, z, kind, malus));
                    break;
                }
                if malus < 0.0 {
                    return Ok(Some(self.blocked(x, y, z)));
                }
            }
        }
        if partial(kind) && node.is_none() {
            node = Some(self.closed(x, y, z, kind));
        }
        Ok(node)
    }

    /// The box test of a jump onto `found`, the node above (x, y, z): whether the mob, standing one step back from (x, z) against the
    /// direction (`side`, `back`), would collide on the way up. Only for a found OPEN or WALKABLE node and a mob narrower than 1.
    #[allow(clippy::too_many_arguments)]
    fn jump_blocked(&self, x: i32, y: i32, z: i32, side: i32, back: i32, found: u32) -> Result<bool, Stop> {
        let q = self.q;
        let found = self.at(found);
        if !((found.kind == OPEN || found.kind == WALKABLE) && q.width < 1.0) {
            return Ok(false);
        }
        let half = q.width as f64 / 2.0;
        let d2 = (x - side) as f64 + 0.5;
        let d3 = (z - back) as f64 + 0.5;
        let bottom = self.floor(x - side, y + 1, z - back)? + 0.001;
        let top = q.height as f64 + self.floor(found.x, found.y, found.z)? - 0.002;
        self.collides([d2 - half, bottom.min(top), d3 - half, d2 + half, bottom.max(top), d3 + half])
    }

    /// getClosedNode
    fn closed(&mut self, x: i32, y: i32, z: i32, kind: u8) -> u32 {
        let n = self.node(x, y, z);
        let malus = self.q.default_malus[kind as usize];
        let found = &mut self.s.nodes[n as usize];
        found.closed = true;
        found.kind = kind;
        found.malus = malus;
        n
    }

    /// findAcceptedNode of 1.21.1 (WalkNodeEvaluator:218). After the first test of the old one, its steps are else-if: after a jump
    /// attempt nothing else runs; the water loop stops above the lowest layer; a fall goes on through OPEN cells whatever their malus.
    #[allow(clippy::too_many_arguments)]
    fn accepted_1211(&mut self, x: i32, y: i32, z: i32, jumps: i32, from_floor: f64, side: i32, back: i32, from_kind: u8) -> Result<Option<u32>, Stop> {
        let q = self.q;
        if self.floor(x, y, z)? - from_floor > f64::max(1.125, q.step as f64) {
            return Ok(None);
        }
        let kind = self.kind(x, y, z)?;
        let malus = self.malus(kind);
        let mut node = None;
        if malus >= 0.0 {
            node = Some(self.cost_to_max(x, y, z, kind, malus));
        }
        if let (true, Some(n)) = (partial(from_kind), node) {
            if self.at(n).malus >= 0.0 && !self.reaches(n)? {
                node = None;
            }
        }
        if kind == WALKABLE {
            return Ok(node);
        }
        let no_way = match node {
            Some(n) => self.at(n).malus < 0.0,
            None => true,
        };
        if no_way && jumps > 0 && (kind != FENCE || q.over_fences != 0) && kind != UNPASSABLE_RAIL && kind != TRAPDOOR && kind != POWDER_SNOW {
            // tryJumpOn
            let Some(n) = self.accepted_1211(x, y + 1, z, jumps - 1, from_floor, side, back, from_kind)? else {
                return Ok(None);
            };
            Ok(if self.jump_blocked(x, y, z, side, back, n)? { None } else { Some(n) })
        } else if kind == WATER && q.float == 0 {
            // tryFindFirstNonWaterBelow
            let mut y = y - 1;
            while y > q.min_y {
                let below = self.kind(x, y, z)?;
                if below != WATER {
                    return Ok(node);
                }
                node = Some(self.cost_to_max(x, y, z, below, self.malus(below)));
                y -= 1;
            }
            Ok(node)
        } else if kind == OPEN {
            // tryFindFirstGroundNodeBelow
            let mut l = y - 1;
            while l >= q.min_y {
                if y - l > q.max_fall {
                    return Ok(Some(self.blocked(x, l, z)));
                }
                let below = self.kind(x, l, z)?;
                let malus = self.malus(below);
                if below != OPEN {
                    return Ok(Some(if malus >= 0.0 { self.cost_to_max(x, l, z, below, malus) } else { self.blocked(x, l, z) }));
                }
                l -= 1;
            }
            Ok(Some(self.blocked(x, y, z)))
        } else if partial(kind) && node.is_none() {
            Ok(Some(self.closed(x, y, z, kind)))
        } else {
            Ok(node)
        }
    }

    fn neighbours(&mut self, n: u32, out: &mut [u32; 8]) -> Result<usize, Stop> {
        if self.new_rules {
            return self.neighbours_1211(n, out);
        }
        let [x, y, z] = self.place(n);
        let above = self.kind(x, y + 1, z)?;
        let here = self.kind(x, y, z)?;
        let mut jumps = 0;
        if self.malus(above) >= 0.0 && here != STICKY_HONEY {
            jumps = self.q.step.max(1.0).floor() as i32;
        }
        let floor = self.floor(x, y, z)?;
        let mut count = 0;
        let mut straight = [None; 4];
        // South, west, east, north.
        for (i, (dx, dz)) in [(0, 1), (-1, 0), (1, 0), (0, -1)].into_iter().enumerate() {
            straight[i] = self.accepted(x + dx, y, z + dz, jumps, floor, dx, dz, here)?;
            if let Some(m) = straight[i] {
                let side = self.at(m);
                if !side.closed && (side.malus >= 0.0 || self.at(n).malus < 0.0) {
                    out[count] = m;
                    count += 1;
                }
            }
        }
        let [south, west, east, north] = straight;
        for (dx, dz, a, b) in [(-1, -1, west, north), (1, -1, east, north), (-1, 1, west, south), (1, 1, east, south)] {
            // The original passes only north or south here.
            let corner = self.accepted(x + dx, y, z + dz, jumps, floor, 0, dz, here)?;
            if let (Some(a), Some(b), Some(c)) = (a, b, corner) {
                if self.diagonal(n, a, b, c) {
                    out[count] = c;
                    count += 1;
                }
            }
        }
        Ok(count)
    }

    /// getNeighbors of 1.21.1 (WalkNodeEvaluator:121): the straight ones in Direction.Plane.HORIZONTAL order (north, east, south,
    /// west), then for each of them with the next one clockwise the corner between, looked up only when the pair allows it, with
    /// the first direction of the pair.
    fn neighbours_1211(&mut self, n: u32, out: &mut [u32; 8]) -> Result<usize, Stop> {
        const PLANE: [(i32, i32); 4] = [(0, -1), (1, 0), (0, 1), (-1, 0)];
        let [x, y, z] = self.place(n);
        let above = self.kind(x, y + 1, z)?;
        let here = self.kind(x, y, z)?;
        let mut jumps = 0;
        if self.malus(above) >= 0.0 && here != STICKY_HONEY {
            jumps = self.q.step.max(1.0).floor() as i32;
        }
        let floor = self.floor(x, y, z)?;
        let mut count = 0;
        let mut straight = [None; 4];
        for (i, (dx, dz)) in PLANE.into_iter().enumerate() {
            straight[i] = self.accepted(x + dx, y, z + dz, jumps, floor, dx, dz, here)?;
            if let Some(m) = straight[i] {
                let side = self.at(m);
                if !side.closed && (side.malus >= 0.0 || self.at(n).malus < 0.0) {
                    out[count] = m;
                    count += 1;
                }
            }
        }
        for i in 0..4 {
            let ((dx, dz), (ex, ez)) = (PLANE[i], PLANE[(i + 1) % 4]);
            let (Some(a), Some(b)) = (straight[i], straight[(i + 1) % 4]) else { continue };
            if !self.pair(n, a, b) {
                continue;
            }
            if let Some(c) = self.accepted(x + dx + ex, y, z + dz + ez, jumps, floor, dx, dz, here)? {
                let corner = self.at(c);
                if !corner.closed && corner.kind != WALKABLE_DOOR && corner.malus >= 0.0 {
                    out[count] = c;
                    count += 1;
                }
            }
        }
        Ok(count)
    }

    /// isDiagonalValid(node, a, b) of 1.21.1: the pair beside a corner, before the corner is looked up.
    fn pair(&self, n: u32, a: u32, b: u32) -> bool {
        let (y, a, b) = (self.at(n).y, self.at(a), self.at(b));
        if b.y > y || a.y > y || a.kind == WALKABLE_DOOR || b.kind == WALKABLE_DOOR {
            return false;
        }
        let between_posts = b.kind == FENCE && a.kind == FENCE && (self.q.width as f64) < 0.5;
        (b.y < y || b.malus >= 0.0 || between_posts) && (a.y < y || a.malus >= 0.0 || between_posts)
    }

    /// isDiagonalValid
    fn diagonal(&self, n: u32, a: u32, b: u32, corner: u32) -> bool {
        let (y, a, b, corner) = (self.at(n).y, self.at(a), self.at(b), self.at(corner));
        if corner.closed || b.y > y || a.y > y || [a.kind, b.kind, corner.kind].contains(&WALKABLE_DOOR) {
            return false;
        }
        let between_posts = b.kind == FENCE && a.kind == FENCE && (self.q.width as f64) < 0.5;
        corner.malus >= 0.0 && (b.y < y || b.malus >= 0.0 || between_posts) && (a.y < y || a.malus >= 0.0 || between_posts)
    }

    /// getBestH, with Target.updateBest
    fn best_h(&mut self, n: u32) -> f32 {
        let d = distance(self.place(n), self.target);
        if d < self.best_distance {
            self.best_distance = d;
            self.best = n;
        }
        d
    }

    fn set_heap(&mut self, at: usize, n: u32) {
        self.s.heap[at] = n;
        self.s.nodes[n as usize].heap = at as i32;
    }

    fn cost_at(&self, at: usize) -> f32 {
        self.s.nodes[self.s.heap[at] as usize].f
    }

    fn up(&mut self, mut at: usize) {
        let n = self.s.heap[at];
        let f = self.at(n).f;
        while at > 0 {
            let parent = (at - 1) >> 1;
            if f >= self.cost_at(parent) {
                break;
            }
            self.set_heap(at, self.s.heap[parent]);
            at = parent;
        }
        self.set_heap(at, n);
    }

    fn down(&mut self, mut at: usize) {
        let n = self.s.heap[at];
        let f = self.at(n).f;
        loop {
            let left = 1 + (at << 1);
            let right = left + 1;
            if left >= self.s.heap.len() {
                break;
            }
            let f1 = self.cost_at(left);
            let f2 = if right < self.s.heap.len() { self.cost_at(right) } else { f32::INFINITY };
            let (child, cost) = if f1 < f2 { (left, f1) } else { (right, f2) };
            if cost >= f {
                break;
            }
            self.set_heap(at, self.s.heap[child]);
            at = child;
        }
        self.set_heap(at, n);
    }

    fn insert(&mut self, n: u32) {
        self.s.heap.push(n);
        self.up(self.s.heap.len() - 1);
    }

    fn pop(&mut self) -> u32 {
        let n = self.s.heap[0];
        let last = self.s.heap.pop().unwrap_or(n);
        if !self.s.heap.is_empty() {
            self.s.heap[0] = last;
            self.down(0);
        }
        self.s.nodes[n as usize].heap = -1;
        n
    }

    fn run(&mut self) -> Result<bool, Stop> {
        let q = self.q;
        let start = self.node(q.start[0], q.start[1], q.start[2]);
        self.s.nodes[start as usize].kind = q.start_type as u8;
        self.s.nodes[start as usize].malus = q.start_malus;
        self.node(q.target[0], q.target[1], q.target[2]);
        let h = self.best_h(start);
        self.s.nodes[start as usize].h = h;
        self.s.nodes[start as usize].f = h;
        self.insert(start);
        let mut visited = 0;
        let mut list = [NOBODY; 8];
        while !self.s.heap.is_empty() {
            visited += 1;
            if visited >= q.limit {
                break;
            }
            let n = self.pop();
            self.s.nodes[n as usize].closed = true;
            if manhattan(self.place(n), self.target) <= q.reach as f32 {
                return Ok(true);
            }
            if distance(self.place(n), q.start) >= q.range {
                continue;
            }
            // All eight first: a later direction can still change a node found by an earlier one.
            let count = self.neighbours(n, &mut list)?;
            for &m in &list[..count] {
                let from = self.at(n);
                let step = distance([from.x, from.y, from.z], self.place(m));
                let node = &mut self.s.nodes[m as usize];
                node.walked = from.walked + step;
                let g = from.g + step + node.malus;
                if node.walked < q.range && (node.heap < 0 || g < node.g) {
                    node.from = n;
                    node.g = g;
                    let h = self.best_h(m) * 1.5;
                    let node = &mut self.s.nodes[m as usize];
                    node.h = h;
                    let (old, new) = (node.f, g + h);
                    node.f = new;
                    let at = node.heap;
                    if at < 0 {
                        self.insert(m);
                    } else if new < old {
                        self.up(at as usize);
                    } else {
                        self.down(at as usize);
                    }
                }
            }
        }
        Ok(false)
    }
}

/// The path is in the first `nodes` places, first node first.
#[derive(Debug, PartialEq, Clone, Copy)]
pub struct Found {
    pub nodes: usize,
    pub reached: bool,
    pub reads: usize,
}

/// A search with the rules of 1.20.1.
pub fn find(q: &Request, w: &World, s: &mut Scratch, out: &mut [[i32; OUT_INTS]], reads: &mut [Read]) -> Result<Found, Stop> {
    search(&widen(q), false, w, s, out, reads)
}

/// A search with the rules of 1.21.1. A request without `HEADER_1211` is refused.
pub fn find_1211(q: &Request1211, w: &World, s: &mut Scratch, out: &mut [[i32; OUT_INTS]], reads: &mut [Read]) -> Result<Found, Stop> {
    if q.header != HEADER_1211 {
        return Err(Stop::Java(-2));
    }
    search(q, true, w, s, out, reads)
}

/// A search with the rules of the version that wrote the request.
pub fn find_wire(q: Wire, w: &World, s: &mut Scratch, out: &mut [[i32; OUT_INTS]], reads: &mut [Read]) -> Result<Found, Stop> {
    match q {
        Wire::V1201(q) => find(q, w, s, out, reads),
        Wire::V1211(q) => find_1211(q, w, s, out, reads),
    }
}

fn search(q: &Request1211, new_rules: bool, w: &World, s: &mut Scratch, out: &mut [[i32; OUT_INTS]], reads: &mut [Read]) -> Result<Found, Stop> {
    let types = if new_rules { TYPES_1211 } else { TYPES } as i32;
    let sane = q.sections > 0 && q.sections <= 256 && q.chunks[0] > 0 && q.chunks[1] > 0
        && (q.chunks[0] as usize).checked_mul(q.chunks[1] as usize) == Some(w.columns.len())
        && (0..types).contains(&q.start_type) && (0..types).contains(&q.rail)
        && q.size.iter().all(|s| (1..=64).contains(s)) && q.step >= 0.0 && q.step <= 128.0
        && (-4096..=4096).contains(&q.min_y)
        && q.start.iter().chain(&q.target).all(|c| (-30_000_512..=30_000_512).contains(c));
    if !sane {
        return Err(Stop::Java(-2));
    }
    s.nodes.clear();
    s.heap.clear();
    s.by_hash.clear();
    s.round = s.round.wrapping_add(1);
    if s.round == 0 {
        s.kinds.fill((0, 0, 0));
        s.round = 1;
    }
    let sections = w.columns.len() * q.sections as usize;
    s.seen.clear();
    s.seen.resize(sections, Cell::new(std::ptr::null()));
    if s.versions.len() < sections {
        s.versions.resize(sections, Cell::new(0));
    }
    let mut search = Search { q, new_rules, w, s, target: q.target, best: 0, best_distance: f32::MAX };
    // If both share a hash, the goal node is the start node, as in the original.
    if hash(q.start[0], q.start[1], q.start[2]) == hash(q.target[0], q.target[1], q.target[2]) {
        search.target = q.start;
    }
    let reached = search.run()?;
    let mut count = 0;
    let mut n = search.best;
    while n != NOBODY {
        // Also ends a ring of nodes, which the shared hashes could in theory produce.
        if count == out.len() {
            return Err(Stop::Java(-3));
        }
        let v = search.at(n);
        let floats = [v.g, v.h, v.f, v.walked, v.malus].map(|f| f.to_bits() as i32);
        out[count] = [
            v.x, v.y, v.z, v.kind as i32, v.heap, v.closed as i32, floats[0], floats[1], floats[2], floats[3], floats[4],
        ];
        count += 1;
        n = v.from;
    }
    out[..count].reverse();
    let mut read = 0;
    for (at, _) in search.s.seen.iter().enumerate().filter(|(_, s)| !s.get().is_null()) {
        let place = reads.get_mut(read).ok_or(Stop::Java(-4))?;
        *place = Read {
            column: (at / q.sections as usize) as u32,
            section: (at % q.sections as usize) as u32,
            version: search.s.versions[at].get(),
        };
        read += 1;
    }
    Ok(Found { nodes: count, reached, reads: read })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::Ordering::Relaxed;

    fn state(raw: u8, collision: u8, floor: f64) -> State {
        State { raw, adjacent: NONE, collision, flags: 0, boxes: 0, floor, shape: std::ptr::null(), unused: [0; 2] }
    }

    fn request() -> Request {
        let default_malus = [
            -1., 0., 0., 0., 0., -1., 0., -1., -1., 8., 8., 0., -1., 8., 16., 8., -1., 0., -1., -1., 4., -1., 8., 0., 0.,
        ];
        Request {
            pos: [2.5, 1.0, 2.5],
            bounds: [2.2, 1.0, 2.2, 2.8, 2.95, 2.8],
            malus: default_malus,
            default_malus,
            width: 0.6,
            height: 1.95,
            step: 0.6,
            range: 35.0,
            start_malus: 0.0,
            size: [1, 2, 1],
            reach: 0,
            limit: 560,
            max_fall: 3,
            pass_doors: 1,
            open_doors: 0,
            float: 0,
            over_fences: 0,
            skip_neighbours: 1,
            rail: RAIL as i32,
            min_y: 0,
            sections: 1,
            chunk: [0, 0],
            chunks: [1, 1],
            start: [2, 1, 2],
            start_type: WALKABLE as i32,
            target: [12, 1, 2],
            generation: 1,
        }
    }

    fn section(solid: impl Fn(i32, i32, i32) -> bool) -> Box<Section> {
        let states = std::array::from_fn(|i| {
            let i = i as i32;
            AtomicU16::new(solid(i & 15, i >> 8, i >> 4 & 15) as u16)
        });
        Box::new(Section { version: AtomicU64::new(7), generation: AtomicU32::new(1), wide: AtomicU32::new(0), states })
    }

    fn search(q: &Request, s: &Section) -> Result<(Vec<[i32; 3]>, bool), Stop> {
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let column = [s as *const Section];
        let w = World { states: &states, columns: &[column.as_ptr()] };
        let mut out = vec![[0; OUT_INTS]; 256];
        let mut reads = [Read { column: 9, section: 9, version: 9 }; 4];
        let found = find(q, &w, &mut Scratch::new(), &mut out, &mut reads)?;
        assert_eq!(reads[..found.reads], [Read { column: 0, section: 0, version: 7 }]);
        let (n, reached) = (found.nodes, found.reached);
        Ok((out[..n].iter().map(|v| [v[0], v[1], v[2]]).collect(), reached))
    }

    /// getBlockPathType at (5, 2, 5) in one section of these state ids, with the neighbours looked at.
    fn single_at(states: &[State], ids: impl Fn(i32, i32, i32) -> u16) -> Result<u8, Stop> {
        let q = Request { skip_neighbours: 0, ..request() };
        with_search(states, ids, &widen(&q), false, |search| {
            let raw = search.raw(5, 2, 5)?;
            search.single(5, 2, 5, raw, None)
        })
    }

    /// A search over one section of these state ids, before its first node, for looking at one step of it.
    fn with_search<R>(states: &[State], ids: impl Fn(i32, i32, i32) -> u16, q: &Request1211, new_rules: bool, f: impl FnOnce(&mut Search) -> R) -> R {
        let all = std::array::from_fn(|i| {
            let i = i as i32;
            AtomicU16::new(ids(i & 15, i >> 8, i >> 4 & 15))
        });
        let s = Section { version: AtomicU64::new(7), generation: AtomicU32::new(1), wide: AtomicU32::new(0), states: all };
        let column = [&s as *const Section];
        let w = World { states, columns: &[column.as_ptr()] };
        let mut scratch = Scratch::new();
        scratch.seen.resize(1, Cell::new(std::ptr::null()));
        scratch.versions.resize(1, Cell::new(0));
        scratch.round = 1;
        let mut search = Search { q, new_rules, w: &w, s: &mut scratch, target: q.target, best: 0, best_distance: f32::MAX };
        f(&mut search)
    }

    /// The same request as Java of 1.21.1 writes it (DANGER_TRAPDOOR has malus 0).
    fn new(q: &Request) -> Request1211 {
        Request1211 { header: HEADER_1211, ..widen(q) }
    }

    /// Runs `q` under both rule sets: (1.20.1, 1.21.1).
    fn both(q: &Request, s: &Section) -> [Result<(Vec<[i32; 3]>, bool), Stop>; 2] {
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let column = [s as *const Section];
        let w = World { states: &states, columns: &[column.as_ptr()] };
        let run = |new_rules: bool| {
            let mut out = vec![[0; OUT_INTS]; 256];
            let mut reads = [Read { column: 9, section: 9, version: 9 }; 4];
            let found = if new_rules { find_1211(&new(q), &w, &mut Scratch::new(), &mut out, &mut reads)? } else { find(q, &w, &mut Scratch::new(), &mut out, &mut reads)? };
            Ok((out[..found.nodes].iter().map(|v| [v[0], v[1], v[2]]).collect(), found.reached))
        };
        [run(false), run(true)]
    }

    /// The neighbours of the start node (5, 1, 5) under each rule set, in output order, and whether a node exists at `probe`.
    fn neighbours_at(states: &[State], ids: impl Fn(i32, i32, i32) -> u16 + Copy, q: &Request, probe: [i32; 3]) -> [(Vec<[i32; 3]>, bool); 2] {
        let q = Request { start: [5, 1, 5], pos: [5.5, 1.0, 5.5], bounds: [5.2, 1.0, 5.2, 5.8, 2.95, 5.8], ..q.clone() };
        [false, true].map(|new_rules| {
            let wide = if new_rules { new(&q) } else { widen(&q) };
            with_search(states, ids, &wide, new_rules, |search| {
                let start = search.node(5, 1, 5);
                search.s.nodes[start as usize].kind = WALKABLE;
                let mut out = [NOBODY; 8];
                let count = search.neighbours(start, &mut out).unwrap();
                let list = out[..count].iter().map(|&m| search.place(m)).collect();
                (list, search.s.by_hash.get(hash(probe[0], probe[1], probe[2])).is_some())
            })
        })
    }

    #[test]
    fn a_stored_open_neighbour_ends_the_scan() {
        // Air, stone, a mod fluid whose FluidType says OPEN beside it, a cactus, a hook that says WALKABLE.
        let states = [
            state(OPEN, EMPTY, 0.0),
            state(BLOCKED, FULL, 1.0),
            State { adjacent: OPEN, ..state(WATER, EMPTY, 0.0) },
            State { adjacent: 15, ..state(DAMAGE_OTHER, EMPTY, 0.0) },
            State { adjacent: WALKABLE, ..state(BLOCKED, FULL, 1.0) },
        ];
        let at = |extra: &[([i32; 3], u16)]| {
            let extra = extra.to_vec();
            single_at(&states, move |x, y, z| extra.iter().find(|e| e.0 == [x, y, z]).map_or((y < 2) as u16, |e| e.1))
        };
        assert_eq!(at(&[]), Ok(WALKABLE));
        assert_eq!(at(&[([6, 2, 5], 3)]), Ok(15));
        // The fluid at (4, 1, 4) is the first neighbour: vanilla stops there with OPEN, the cactus is never looked at.
        assert_eq!(at(&[([4, 1, 4], 2)]), Ok(OPEN));
        assert_eq!(at(&[([4, 1, 4], 2), ([6, 2, 5], 3)]), Ok(OPEN));
        // A hook that gives back WALKABLE also ends the scan.
        assert_eq!(at(&[([4, 1, 4], 4), ([6, 2, 5], 3)]), Ok(WALKABLE));
        // Nothing stored yet: Java.
        let mut unknown = states;
        unknown[3].adjacent = UNKNOWN;
        assert_eq!(single_at(&unknown, |x, y, z| if [x, y, z] == [6, 2, 5] { 3 } else { (y < 2) as u16 }), Err(Stop::Java(3)));
    }

    #[test]
    fn straight_and_around_a_wall() {
        let (path, reached) = search(&request(), &section(|_, y, _| y == 0)).unwrap();
        assert!(reached);
        assert_eq!(path, (2..=12).map(|x| [x, 1, 2]).collect::<Vec<_>>());
        let (path, reached) = search(&request(), &section(|x, y, z| y == 0 || x == 7 && y < 5 && z < 9)).unwrap();
        assert!(reached && path.iter().any(|p| p[0] == 7 && p[2] >= 9));
        assert!(path.windows(2).all(|p| (p[0][0] - p[1][0]).abs() <= 1 && (p[0][2] - p[1][2]).abs() <= 1));
    }

    #[test]
    fn climbs_one_block_but_not_two() {
        let one = section(|x, y, _| y == 0 || x >= 7 && y == 1);
        let (path, reached) = search(&Request { target: [12, 2, 2], ..request() }, &one).unwrap();
        assert!(reached && path.last() == Some(&[12, 2, 2]));
        let two = section(|x, y, _| y == 0 || x >= 7 && y <= 2);
        let (_, reached) = search(&Request { target: [12, 3, 2], ..request() }, &two).unwrap();
        assert!(!reached);
    }

    #[test]
    fn asks_for_old_sections_and_refuses_bad_requests() {
        let s = section(|_, y, _| y == 0);
        assert_eq!(search(&Request { generation: 2, ..request() }, &s), Err(Stop::Missing(0, 0, 0)));
        assert_eq!(search(&Request { chunks: [2, 2], ..request() }, &s), Err(Stop::Java(-2)));
        s.states[(1 << 8 | 2 << 4 | 5) as usize].store(9, Relaxed);
        assert_eq!(search(&request(), &s), Err(Stop::Java(9)));
    }

    /// A port of IndirectMerger as it stands, for any two shapes.
    fn slow(a: &[f64], b: &[f64]) -> Vec<(i32, i32)> {
        let (mut d0, mut list) = (f64::NAN, Vec::new());
        let (mut i, mut j) = (0, 0);
        while i < a.len() || j < b.len() {
            let (end_a, end_b) = (i >= a.len(), j >= b.len());
            let first = !end_a && (end_b || a[i] < b[j] + 1.0E-7);
            if first {
                i += 1;
                if j == 0 || end_b {
                    continue;
                }
            } else {
                j += 1;
                if i == 0 || end_a {
                    continue;
                }
            }
            let d1 = if first { a[i - 1] } else { b[j - 1] };
            let pair = (i as i32 - 1, j as i32 - 1);
            if !(d0 >= d1 - 1.0E-7) {
                list.push(pair);
                d0 = d1;
            } else {
                *list.last_mut().unwrap() = pair;
            }
        }
        list.pop();
        list
    }

    #[test]
    fn shares_the_same_cells_as_the_merger() {
        let borders = [0.0, 0.25, 0.5, 0.5 + 5.0E-8, 0.8125, 1.0];
        let near = [-3.0E-7, -1.0E-7, -5.0E-8, 0.0, 5.0E-8, 1.0E-7, 3.0E-7, 0.1];
        let ends: Vec<f64> = borders.iter().flat_map(|b| near.map(|n| b + n)).chain([-0.7, 1.9]).collect();
        let mut hits = 0;
        for offset in [0.0, 71.0, -4519.0] {
            let moved: Vec<f64> = borders.iter().map(|b| b + offset).collect();
            for &low in &ends {
                for &high in ends.iter().filter(|&&h| h - low > 4.0E-7) {
                    let b = [low + offset, high + offset];
                    let want = slow(&moved, &b).iter().filter(|p| p.1 == 0 && (0..5).contains(&p.0)).fold(0u64, |m, p| m | 1 << p.0);
                    assert_eq!(shared(&borders, offset, b), want, "{offset} {low} {high}");
                    hits += (want != 0) as u32;
                }
            }
        }
        assert!(hits > 1000);
    }

    #[test]
    fn merged_shapes_use_their_full_cells() {
        // A stair: the lower half, and the upper half where z is large.
        let bits = |n: u64| f64::from_bits(n);
        let stair = [0., 0., 0., 1., 1., 1., 0., 1., 0., 0.5, 1., 0., 0.5, 1., bits(0b11), bits(0b10)];
        let hit = |b: [f64; 6]| merged(&stair, [1, 2, 2], [5.0, 64.0, 7.0], b);
        assert!(hit([5.2, 64.4, 7.1, 5.8, 66.0, 7.4]));
        assert!(!hit([5.2, 64.5, 7.1, 5.8, 66.0, 7.5]));
        assert!(hit([5.2, 64.5, 7.1, 5.8, 66.0, 7.6]));
        assert!(!hit([5.2, 65.0, 7.1, 5.8, 66.0, 7.6]));
    }

    /// Random little worlds with every branch of findAcceptedNode: water, doors, fences, trapdoors, lava, cactus, pits.
    fn golden_world(seed: u64) -> (Vec<State>, Box<Section>) {
        let mut r = seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1;
        let mut next = move || {
            r ^= r << 13;
            r ^= r >> 7;
            r ^= r << 17;
            r
        };
        let states = vec![
            state(OPEN, EMPTY, 0.0),
            state(BLOCKED, FULL, 1.0),
            State { flags: IS_WATER, ..state(WATER, EMPTY, 0.0) },
            state(DOOR_WOOD_CLOSED, FULL, 1.0),
            state(TRAPDOOR, EMPTY, 0.0),
            state(FENCE, FULL, 1.0),
            State { adjacent: 13, ..state(LAVA, EMPTY, 0.0) },
            State { adjacent: 15, ..state(DAMAGE_OTHER, FULL, 1.0) },
            state(DOOR_IRON_CLOSED, FULL, 1.0),
            state(RAIL, EMPTY, 0.0),
            state(POWDER_SNOW, EMPTY, 0.0),
        ];
        let mut ids = [0u16; 4096];
        for x in 0..16 {
            for z in 0..16 {
                let ground = 1 + (next() % 3) as i32;
                for y in 0..ground {
                    ids[(y << 8 | z << 4 | x) as usize] = 1;
                }
                let roll = next() % 40;
                let (id, high) = match roll {
                    0..=2 => (2, 2),
                    3 => (3, 2),
                    4 => (4, 1),
                    5 => (5, 1),
                    6 => (6, 1),
                    7 => (7, 1),
                    8 => (8, 2),
                    9 => (9, 1),
                    10 => (10, 1),
                    11..=13 => (1, 1 + (next() % 3) as i32),
                    14..=15 => (0, -(ground - 1).min(2)),
                    _ => (0, 0),
                };
                if high < 0 {
                    for y in ground + high..ground {
                        ids[(y << 8 | z << 4 | x) as usize] = 0;
                    }
                }
                for y in ground..ground + high.max(0) {
                    ids[(y << 8 | z << 4 | x) as usize] = id;
                }
            }
        }
        let all = std::array::from_fn(|i| AtomicU16::new(ids[i]));
        (states, Box::new(Section { version: AtomicU64::new(7), generation: AtomicU32::new(1), wide: AtomicU32::new(0), states: all }))
    }

    fn golden_requests(seed: u64) -> Vec<Request> {
        let base = Request { pos: [3.5, 4.0, 3.5], bounds: [3.2, 4.0, 3.2, 3.8, 5.95, 3.8], start: [3, 4, 3], target: [12, 3, 11], limit: 900, ..request() };
        let mut v = vec![
            base.clone(),
            Request { skip_neighbours: 0, ..base.clone() },
            Request { open_doors: 1, step: 1.0, ..base.clone() },
            Request { over_fences: 1, float: 1, ..base.clone() },
            Request { pass_doors: 0, max_fall: 1, reach: 1, ..base.clone() },
            Request { width: 1.4, height: 0.9, size: [2, 1, 2], bounds: [2.8, 4.0, 2.8, 4.2, 4.9, 4.2], ..base.clone() },
            Request { width: 0.4, rail: UNPASSABLE_RAIL as i32, start: [12, 4, 11], target: [2, 3, 2], ..base.clone() },
        ];
        let mut swim = Request { skip_neighbours: 0, ..base.clone() };
        swim.malus[WATER as usize] = 0.0;
        swim.malus[OPEN as usize] = -1.0;
        swim.malus[DOOR_WOOD_CLOSED as usize] = 2.0;
        v.push(swim);
        for q in v.iter_mut() {
            q.target[1] = 1 + (seed % 5) as i32;
        }
        v
    }

    /// Everything of each answer: every node with all its fields, reached, the reads, or the stop.
    fn fingerprint(rules: impl Fn(&Request, &World, &mut Scratch, &mut [[i32; OUT_INTS]], &mut [Read]) -> Result<Found, Stop>) -> u64 {
        let mut h = 0xcbf2_9ce4_8422_2325u64;
        let mut eat = |v: i64| {
            for b in v.to_le_bytes() {
                h = (h ^ b as u64).wrapping_mul(0x100_0000_01b3);
            }
        };
        let mut scratch = Scratch::new();
        let mut kinds = [0u32; 8];
        for seed in 0..60 {
            let (states, s) = golden_world(seed);
            let column = [&*s as *const Section];
            let w = World { states: &states, columns: &[column.as_ptr()] };
            for q in golden_requests(seed) {
                let mut out = vec![[0; OUT_INTS]; MAX_PATH];
                let mut reads = vec![Read { column: 9, section: 9, version: 9 }; 8];
                match rules(&q, &w, &mut scratch, &mut out, &mut reads) {
                    Ok(f) => {
                        kinds[f.reached as usize] += 1;
                        eat(f.nodes as i64);
                        eat(f.reached as i64);
                        eat(f.reads as i64);
                        out[..f.nodes].iter().flatten().for_each(|&v| eat(v as i64));
                    }
                    Err(Stop::Java(why)) => {
                        kinds[2] += 1;
                        eat(-1000 + why as i64)
                    }
                    Err(Stop::Missing(x, y, z)) => {
                        kinds[3] += 1;
                        eat(-2000 + (x + y + z) as i64)
                    }
                }
            }
        }
        println!("not reached, reached, java, missing: {:?}", &kinds[..4]);
        h
    }

    /// Recorded from path.rs before the 1.21.1 rules were added: the 1.20.1 answers must stay bit for bit the same.
    #[test]
    fn rules_of_1201_unchanged() {
        let f = fingerprint(find);
        assert_eq!(f, 0xeaee_898d_3e74_4e04, "{f:#x}");
    }

    #[test]
    fn requests_of_1201_go_the_old_way() {
        // Through the entry that Java calls, the 1.20.1 answers are the recorded ones too.
        let f = fingerprint(|q, w, s, o, r| {
            // SAFETY: a Request, 8-aligned, alive during the call.
            let wire = unsafe { Wire::at(q as *const Request as *const u8) };
            assert!(matches!(wire, Wire::V1201(_)));
            find_wire(wire, w, s, o, r)
        });
        assert_eq!(f, 0xeaee_898d_3e74_4e04, "{f:#x}");
        // The mob's x stands where the header is, and 1.20.1 Java sends only finite numbers.
        assert!(f64::from_bits(HEADER_1211).is_nan());
        let q = new(&request());
        // SAFETY: as above.
        assert!(matches!(unsafe { Wire::at(&q as *const Request1211 as *const u8) }, Wire::V1211(_)));
        let s = section(|_, y, _| y == 0);
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let column = [&*s as *const Section];
        let w = World { states: &states, columns: &[column.as_ptr()] };
        let mut out = vec![[0; OUT_INTS]; 64];
        let mut reads = [Read { column: 9, section: 9, version: 9 }; 4];
        assert_eq!(find_1211(&widen(&request()), &w, &mut Scratch::new(), &mut out, &mut reads), Err(Stop::Java(-2)));
        // DANGER_TRAPDOOR is a start type only on 1.21.1.
        assert_eq!(find(&Request { start_type: 25, ..request() }, &w, &mut Scratch::new(), &mut out, &mut reads), Err(Stop::Java(-2)));
        assert!(find_1211(&new(&Request { start_type: 25, ..request() }), &w, &mut Scratch::new(), &mut out, &mut reads).is_ok());
    }

    #[test]
    fn a_trapdoor_below_is_a_danger_on_1211() {
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0), state(TRAPDOOR, EMPTY, 0.0)];
        let ids = |x, y, z| if [x, y, z] == [5, 1, 5] { 2 } else { (y < 1) as u16 };
        let q = Request { skip_neighbours: 0, ..request() };
        let kinds = [false, true].map(|new_rules| {
            let wide = if new_rules { new(&q) } else { widen(&q) };
            with_search(&states, ids, &wide, new_rules, |search| search.single(5, 2, 5, OPEN, None))
        });
        assert_eq!(kinds, [Ok(WALKABLE), Ok(DANGER_TRAPDOOR)]);
    }

    #[test]
    fn a_raw_walkable_is_not_scanned_on_1211() {
        // A block that a mod's hook gives the raw type WALKABLE, a cactus beside it.
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0), state(WALKABLE, EMPTY, 0.0), State { adjacent: 15, ..state(DAMAGE_OTHER, EMPTY, 0.0) }];
        let ids = |x, y, z| match [x, y, z] {
            [5, 2, 5] => 2,
            [6, 2, 5] => 3,
            _ => (y < 2) as u16,
        };
        let q = Request { skip_neighbours: 0, ..request() };
        let kinds = [false, true].map(|new_rules| {
            let wide = if new_rules { new(&q) } else { widen(&q) };
            with_search(&states, ids, &wide, new_rules, |search| {
                let raw = search.raw(5, 2, 5)?;
                search.single(5, 2, 5, raw, None)
            })
        });
        // 1.20.1 getBlockPathTypeStatic scanned any WALKABLE (DANGER_OTHER = 15); 1.21.1 getPathTypeStatic returns a raw non-OPEN type as it is.
        assert_eq!(kinds, [Ok(15), Ok(WALKABLE)]);
        // Air above ground is still scanned on 1.21.1 (the default arm).
        let air = |x, y, z| if [x, y, z] == [6, 2, 5] { 3 } else { (y < 2) as u16 };
        let kind = with_search(&states, air, &new(&q), true, |search| search.single(5, 2, 5, OPEN, None));
        assert_eq!(kind, Ok(15));
    }

    #[test]
    fn straight_neighbours_north_east_south_west_on_1211() {
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let [old, new] = neighbours_at(&states, |_, y, _| (y < 1) as u16, &request(), [0, 0, 0]);
        let around = |list: &[(i32, i32)]| list.iter().map(|&(dx, dz)| [5 + dx, 1, 5 + dz]).collect::<Vec<_>>();
        // South, west, east, north; then NW, NE, SW, SE.
        assert_eq!(old.0, around(&[(0, 1), (-1, 0), (1, 0), (0, -1), (-1, -1), (1, -1), (-1, 1), (1, 1)]));
        // North, east, south, west; then NE, SE, SW, NW.
        assert_eq!(new.0, around(&[(0, -1), (1, 0), (0, 1), (-1, 0), (1, -1), (1, 1), (-1, 1), (-1, -1)]));
    }

    #[test]
    fn corners_are_looked_up_only_after_their_pair_on_1211() {
        // A wall north of the start, two high: the north neighbour is nothing, so 1.21.1 never looks at NE or NW.
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let ids = |x, y, z| (y < 1 || x == 5 && z == 4 && y <= 2) as u16;
        let [old, new] = neighbours_at(&states, ids, &request(), [6, 1, 4]);
        assert!(old.1, "1.20.1 made the NE node");
        assert!(!new.1, "1.21.1 did not");
        assert!(!old.0.contains(&[6, 1, 4]) && !new.0.contains(&[6, 1, 4]));
        assert_eq!(new.0, [[6, 1, 5], [5, 1, 6], [4, 1, 5], [6, 1, 6], [4, 1, 6]]);
    }

    #[test]
    fn a_corner_jump_tests_the_box_of_the_first_direction_on_1211() {
        // A step at the SE corner and a ceiling over the east cell. 1.20.1 tests the jump from the east cell (it passes SOUTH) and
        // hits the ceiling; 1.21.1 passes EAST, the first of the pair, and tests from the south cell, which is free.
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let ids = |x, y, z| (y < 1 || [x, y, z] == [6, 1, 6] || [x, y, z] == [6, 3, 5]) as u16;
        let [old, new] = neighbours_at(&states, ids, &request(), [6, 2, 6]);
        assert!(!old.0.contains(&[6, 2, 6]));
        assert!(new.0.contains(&[6, 2, 6]));
        // The mirror image: the ceiling over the south cell. Now 1.20.1 (SOUTH: from the east cell) goes up and 1.21.1 does not.
        let ids = |x, y, z| (y < 1 || [x, y, z] == [6, 1, 6] || [x, y, z] == [5, 3, 6]) as u16;
        let [old, new] = neighbours_at(&states, ids, &request(), [6, 2, 6]);
        assert!(old.0.contains(&[6, 2, 6]));
        assert!(!new.0.contains(&[6, 2, 6]));
    }

    /// findAcceptedNode at (6, y, 5) from a WALKABLE start, under both rule sets: the node's place, kind and closed.
    fn accepted_at(states: &[State], ids: impl Fn(i32, i32, i32) -> u16 + Copy, q: &Request, y: i32, jumps: i32, from_floor: f64) -> [Option<([i32; 3], u8, bool)>; 2] {
        [false, true].map(|new_rules| {
            let wide = if new_rules { new(q) } else { widen(q) };
            with_search(states, ids, &wide, new_rules, |search| {
                let n = search.accepted(6, y, 5, jumps, from_floor, 1, 0, WALKABLE).unwrap()?;
                let node = search.at(n);
                Some((search.place(n), node.kind, node.closed))
            })
        })
    }

    #[test]
    fn after_a_jump_attempt_nothing_else_runs_on_1211() {
        // A closed wooden door, two high, under stone. The jump finds nothing; 1.20.1 then makes the closed door node, 1.21.1 does not.
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0), state(DOOR_WOOD_CLOSED, FULL, 1.0)];
        let ids = |x, y, z| match [x, y, z] {
            [6, 1 | 2, 5] => 2,
            [6, 3, 5] => 1,
            _ => (y < 1) as u16,
        };
        let [old, new] = accepted_at(&states, ids, &request(), 1, 1, 1.0);
        assert_eq!(old, Some(([6, 1, 5], DOOR_WOOD_CLOSED, true)));
        assert_eq!(new, None);
        // Without a jump both make it.
        let [old, new] = accepted_at(&states, ids, &request(), 1, 0, 1.0);
        assert_eq!(old, new);
        assert_eq!(new, Some(([6, 1, 5], DOOR_WOOD_CLOSED, true)));
    }

    #[test]
    fn the_water_loop_stops_above_the_lowest_layer_on_1211() {
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0), State { flags: IS_WATER, ..state(WATER, EMPTY, 0.0) }];
        let ids = |x, y, z| if x == 6 && z == 5 && y <= 3 { 2 } else { (y < 1) as u16 };
        let [old, new] = accepted_at(&states, ids, &request(), 3, 0, 2.0);
        assert_eq!(old, Some(([6, 0, 5], WATER, false)));
        assert_eq!(new, Some(([6, 1, 5], WATER, false)));
        // Above the bottom both go down to the same place.
        let ids = |x, y, z| if x == 6 && z == 5 && (2..=4).contains(&y) { 2 } else { (y < 2) as u16 };
        let [old, new] = accepted_at(&states, ids, &request(), 4, 0, 3.0);
        assert_eq!(old, new);
        assert_eq!(new, Some(([6, 2, 5], WATER, false)));
    }

    #[test]
    fn a_fall_goes_through_open_cells_with_a_negative_malus_on_1211() {
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let mut q = Request { size: [1, 1, 1], ..request() };
        q.malus[OPEN as usize] = -1.0;
        let [old, new] = accepted_at(&states, |_, y, _| (y < 1) as u16, &q, 3, 0, 2.0);
        assert_eq!(old, Some(([6, 2, 5], BLOCKED, false)));
        assert_eq!(new, Some(([6, 1, 5], WALKABLE, false)));
        // With the usual malus both land on the ground; too deep a fall ends blocked in both.
        let q = Request { size: [1, 1, 1], ..request() };
        let [old, new] = accepted_at(&states, |_, y, _| (y < 1) as u16, &q, 3, 0, 2.0);
        assert_eq!(old, new);
        let q = Request { size: [1, 1, 1], max_fall: 1, ..request() };
        let [old, new] = accepted_at(&states, |_, y, _| (y < 1) as u16, &q, 3, 0, 2.0);
        assert_eq!(old, Some(([6, 1, 5], BLOCKED, false)));
        assert_eq!(old, new);
    }

    #[test]
    fn same_cache_slot_as_java() {
        // From Java: (int) HashCommon.mix(BlockPos.asLong(x, y, z)) & 4095, fastutil 8.5.12.
        for ((x, y, z), key, slot) in [
            ((5, 2, 5), 0x1_4000_0050_02u64, 1951),
            ((-1, 64, -7), 0xffff_ffff_ffff_9040, 1831),
            ((30_000_000, -64, -30_000_000), 0x7270_e023_63c8_0fc0, 2873),
            ((123, 300, 456), 0x1ec0_001c_812c, 3448),
        ] {
            assert_eq!(block_key(x, y, z), key);
            assert_eq!(cache_slot(key), slot);
        }
    }

    fn type_cache() -> Box<TypeCache> {
        Box::new(TypeCache { positions: std::array::from_fn(|_| AtomicU64::new(0)), kinds: std::array::from_fn(|_| AtomicU8::new(CACHE_EMPTY)) })
    }

    fn cache_put(cache: &TypeCache, x: i32, y: i32, z: i32, kind: u8) {
        let key = block_key(x, y, z);
        cache.positions[cache_slot(key)].store(key, Relaxed);
        cache.kinds[cache_slot(key)].store(kind, Relaxed);
    }

    #[test]
    fn a_stale_path_type_cache_entry_goes_to_java_on_1211() {
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0), State { adjacent: 15, ..state(DAMAGE_OTHER, EMPTY, 0.0) }];
        let ids = |_: i32, y: i32, _: i32| (y < 2) as u16;
        let q = Request { skip_neighbours: 0, ..request() };
        let cache = type_cache();
        let at = |cache: &TypeCache| {
            let q = Request1211 { cache: cache as *const TypeCache as u64, ..new(&q) };
            with_search(&states, ids, &q, true, |search| {
                let raw = search.raw(5, 2, 5)?;
                search.single(5, 2, 5, raw, None)
            })
        };
        // Empty, or holding the types the blocks have now: as without the cache.
        assert_eq!(at(&cache), Ok(WALKABLE));
        cache_put(&cache, 5, 2, 5, OPEN);
        cache_put(&cache, 5, 1, 5, BLOCKED);
        cache_put(&cache, 6, 2, 5, OPEN);
        assert_eq!(at(&cache), Ok(WALKABLE));
        // The cell itself, the block below or a neighbour cached with another type (a piston moved, a chunk loaded since): Java.
        for (x, y, z, kind) in [(5, 2, 5, BLOCKED), (5, 1, 5, OPEN), (6, 2, 5, DAMAGE_OTHER)] {
            let stale = type_cache();
            cache_put(&stale, x, y, z, kind);
            assert_eq!(at(&stale), Err(Stop::Java(-6)), "{x} {y} {z}");
        }
        // An invalidated slot (null) or one holding another position does not count.
        let other = type_cache();
        cache_put(&other, 5, 2, 5, BLOCKED);
        other.kinds[cache_slot(block_key(5, 2, 5))].store(CACHE_EMPTY, Relaxed);
        assert_eq!(at(&other), Ok(WALKABLE));
        other.kinds[cache_slot(block_key(5, 2, 5))].store(BLOCKED, Relaxed);
        other.positions[cache_slot(block_key(5, 2, 5))].store(block_key(5, 2, 5) ^ 1 << 12, Relaxed);
        assert_eq!(at(&other), Ok(WALKABLE));
        // A whole search: a stale entry on the way stops it, and 1.20.1 requests never look at a cache.
        let s = section(|_, y, _| y == 0);
        let stale = type_cache();
        cache_put(&stale, 7, 1, 2, BLOCKED);
        let states = [state(OPEN, EMPTY, 0.0), state(BLOCKED, FULL, 1.0)];
        let column = [&*s as *const Section];
        let w = World { states: &states, columns: &[column.as_ptr()] };
        let mut out = vec![[0; OUT_INTS]; 256];
        let mut reads = [Read { column: 9, section: 9, version: 9 }; 4];
        let q = Request1211 { cache: &*stale as *const TypeCache as u64, ..new(&request()) };
        assert_eq!(find_1211(&q, &w, &mut Scratch::new(), &mut out, &mut reads), Err(Stop::Java(-6)));
        assert!(find_1211(&new(&request()), &w, &mut Scratch::new(), &mut out, &mut reads).is_ok());
    }

    #[test]
    fn straight_and_around_a_wall_on_1211() {
        let [_, new] = both(&request(), &section(|_, y, _| y == 0));
        let (path, reached) = new.unwrap();
        assert!(reached);
        assert_eq!(path, (2..=12).map(|x| [x, 1, 2]).collect::<Vec<_>>());
        let [_, new] = both(&request(), &section(|x, y, z| y == 0 || x == 7 && y < 5 && z < 9));
        let (path, reached) = new.unwrap();
        assert!(reached && path.iter().any(|p| p[0] == 7 && p[2] >= 9));
        assert!(path.windows(2).all(|p| (p[0][0] - p[1][0]).abs() <= 1 && (p[0][2] - p[1][2]).abs() <= 1));
    }

    #[test]
    fn climbs_one_block_but_not_two_on_1211() {
        let one = section(|x, y, _| y == 0 || x >= 7 && y == 1);
        let [_, new] = both(&Request { target: [12, 2, 2], ..request() }, &one);
        let (path, reached) = new.unwrap();
        assert!(reached && path.last() == Some(&[12, 2, 2]));
        let two = section(|x, y, _| y == 0 || x >= 7 && y <= 2);
        let [_, new] = both(&Request { target: [12, 3, 2], ..request() }, &two);
        assert!(!new.unwrap().1);
    }

    #[test]
    fn same_hash_as_java() {
        assert_eq!(hash(1, 2, 3), 0x0300_0102);
        assert_eq!(hash(5, 64, 7), hash(5, 64, 7 + 256));
        assert_ne!(hash(-1, 64, 0), hash(1, 64, 0));
    }
}
