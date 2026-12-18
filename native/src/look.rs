//! Native batch runner for ordered parallel look-ahead (SLAB copies and PATH searches).
//! Reads only native memory without locks; Acquire-loads version before generation and states so concurrent writes are caught by the owner.
use crate::path;
use std::sync::atomic::Ordering::Acquire;

pub const LOOK_ABI: i64 = 0x4F52_4401;
pub const MAGIC: u32 = 0x4C4F_4F4B;
pub const VERSION: u32 = 1;
pub const MAX_ITEMS: u32 = 32;
pub const MAX_SLAB_READS: usize = 16;
pub const MAX_EDGE: u8 = 8;

pub const KIND_SLAB: u32 = 1;
pub const KIND_PATH: u32 = 2;

pub const OK: i32 = 0;
pub const MISSING: i32 = 1;
pub const TOO_BIG: i32 = 2;
pub const JAVA: i32 = 3;
pub const NOT_RUN: i32 = -1;

pub const BAD_MAGIC: i32 = -1;
pub const BAD_VERSION: i32 = -2;
pub const TOO_MANY: i32 = -3;
pub const BAD_ITEM: i32 = -4;

#[repr(C)]
pub struct Header {
    pub magic: u32,
    pub version: u32,
    pub count: u32,
    pub reserved: u32,
    pub items: u64,
    pub reserved2: u64,
}

#[repr(C)]
pub struct ItemHead {
    pub kind: u32,
    pub status: i32,
    pub size: u32,
    pub reserved: u32,
}

#[repr(C)]
pub struct SlabBody {
    pub origin: [i32; 3],
    pub size: [u8; 3],
    pub reserved: u8,
    pub chunk: [i32; 2],
    pub dims: [u32; 2],
    pub min_y: i32,
    pub sections: i32,
    pub columns: u64,
    pub out: u64,
    pub reads: u64,
    pub generation: u32,
    pub reserved2: u32,
}

#[repr(C)]
pub struct PathBody {
    pub request: u64,
    pub columns: u64,
    pub columns_len: u32,
    pub reserved: u32,
    pub out: u64,
    pub reads: u64,
    pub answer: i32,
    pub reserved2: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SlabRead {
    pub copy: u64,
    pub version: u64,
}

pub const ITEM_HEAD: usize = std::mem::size_of::<ItemHead>();
pub const SLAB_ITEM: usize = ITEM_HEAD + std::mem::size_of::<SlabBody>();
pub const PATH_ITEM: usize = ITEM_HEAD + std::mem::size_of::<PathBody>();

const _: () = assert!(std::mem::size_of::<Header>() == 32);
const _: () = assert!(ITEM_HEAD == 16);
const _: () = assert!(std::mem::size_of::<SlabBody>() == 72);
const _: () = assert!(std::mem::size_of::<PathBody>() == 48);
const _: () = assert!(std::mem::size_of::<SlabRead>() == 16);

pub type PathFn<'a> = dyn FnMut(path::Wire, &path::World, &mut [[i32; path::OUT_INTS]], &mut [path::Read]) -> Result<path::Found, path::Stop> + 'a;

fn aligned(address: u64, to: u64) -> bool {
    address != 0 && address % to == 0
}

/// Validates the batch header and items, then executes them in order.
/// # Safety
/// `batch` and all nested addresses must remain valid for the call; only section contents may change concurrently.
pub unsafe fn run(batch: *mut Header, states: &[path::State], find: &mut PathFn) -> i32 {
    // SAFETY: the caller's promise.
    let header = unsafe { &*batch };
    if header.magic != MAGIC {
        return BAD_MAGIC;
    }
    if header.version != VERSION {
        return BAD_VERSION;
    }
    if header.count > MAX_ITEMS {
        return TOO_MANY;
    }
    if header.count > 0 && !aligned(header.items, 8) {
        return BAD_ITEM;
    }
    let mut at = header.items;
    for _ in 0..header.count {
        // SAFETY: items follow each other, each with its size (caller's promise).
        let item = unsafe { &mut *(at as *mut ItemHead) };
        let need = match item.kind {
            KIND_SLAB => SLAB_ITEM,
            KIND_PATH => PATH_ITEM,
            _ => return BAD_ITEM,
        };
        if (item.size as usize) < need || item.size % 8 != 0 {
            return BAD_ITEM;
        }
        item.status = NOT_RUN;
        at += item.size as u64;
    }
    let mut at = header.items;
    for _ in 0..header.count {
        // SAFETY: checked above.
        let item = unsafe { &mut *(at as *mut ItemHead) };
        let body = at + ITEM_HEAD as u64;
        item.status = match item.kind {
            // SAFETY: the item is large enough for its body (checked above).
            KIND_SLAB => unsafe { slab(&*(body as *const SlabBody), states) },
            _ => unsafe { path_item(&mut *(body as *mut PathBody), states, find) },
        };
        at += item.size as u64;
    }
    0
}

/// Copies a 3D slab of state IDs and records the read set.
/// # Safety
/// All buffer addresses in `b` must be valid and live for the call.
pub unsafe fn slab(b: &SlabBody, states: &[path::State]) -> i32 {
    let [sx, sy, sz] = b.size;
    if [sx, sy, sz].iter().any(|s| *s == 0 || *s > MAX_EDGE)
        || !(1..=2).contains(&b.dims[0])
        || !(1..=2).contains(&b.dims[1])
        || !(1..=256).contains(&b.sections)
        || !aligned(b.columns, 8)
        || !aligned(b.out, 2)
        || !aligned(b.reads, 8)
    {
        return JAVA;
    }
    let (sx, sy, sz) = (sx as i32, sy as i32, sz as i32);
    let (width, depth) = (b.dims[0] as i32, b.dims[1] as i32);
    // SAFETY: the caller's promise: `width * depth` column pointers, `sx*sy*sz` u16 and a read set.
    let (columns, out, count, reads) = unsafe {
        (
            std::slice::from_raw_parts(b.columns as *const *const *const path::Section, (width * depth) as usize),
            std::slice::from_raw_parts_mut(b.out as *mut u16, (sx * sy * sz) as usize),
            &mut *(b.reads as *mut u32),
            std::slice::from_raw_parts_mut((b.reads + 8) as *mut SlabRead, MAX_SLAB_READS),
        )
    };
    *count = 0;
    let mut used = 0usize;
    let [x0, y0, z0] = b.origin;
    let mut i = 0usize;
    for y in y0..y0 + sy {
        let height = y - b.min_y;
        let index = height >> 4;
        if height < 0 || index >= b.sections {
            return MISSING;
        }
        for z in z0..z0 + sz {
            let cz = (z >> 4) - b.chunk[1];
            let mut last: (i32, *const path::Section) = (i32::MIN, std::ptr::null());
            for x in x0..x0 + sx {
                let cx = (x >> 4) - b.chunk[0];
                if cx != last.0 {
                    if cx < 0 || cx >= width || cz < 0 || cz >= depth {
                        return MISSING;
                    }
                    let column = columns[(cx * depth + cz) as usize];
                    if column.is_null() {
                        return MISSING;
                    }
                    // SAFETY: Java gives `sections` pointers per column, each null or a copy it keeps alive.
                    let section = unsafe { *column.add(index as usize) };
                    // SAFETY: as above; null is checked by as_ref.
                    let Some(s) = (unsafe { section.as_ref() }) else { return MISSING };
                    let address = section as u64;
                    if !reads[..used].iter().any(|r| r.copy == address) {
                        if used == MAX_SLAB_READS {
                            return TOO_BIG;
                        }
                        // Load version before generation, and both before states: writers clear generation before
                        // bumping version, so reverse order could pair an old generation with a stale mark version.
                        let version = s.version.load(Acquire);
                        if s.generation.load(Acquire) != b.generation {
                            return MISSING;
                        }
                        reads[used] = SlabRead { copy: address, version };
                        used += 1;
                    } else if s.generation.load(Acquire) != b.generation {
                        return MISSING;
                    }
                    last = (cx, section);
                }
                // SAFETY: set just above for this chunk, non-null.
                let s = unsafe { &*last.1 };
                let id = s.states[((height & 15) << 8 | (z & 15) << 4 | (x & 15)) as usize].load(Acquire);
                if id as usize >= states.len() {
                    return JAVA;
                }
                out[i] = id;
                i += 1;
            }
        }
    }
    *count = used as u32;
    OK
}

/// Runs one predicted path search into its own buffers.
/// # Safety
/// All buffer addresses in `b` must be valid as for `NativeLib.path`.
unsafe fn path_item(b: &mut PathBody, states: &[path::State], find: &mut PathFn) -> i32 {
    if !aligned(b.request, 8) || !aligned(b.columns, 8) || !aligned(b.out, 8) || !aligned(b.reads, 8) || b.columns_len == 0 {
        b.answer = -1;
        return JAVA;
    }
    // SAFETY: the caller's promise, as for NativeLib.path.
    let (request, columns, out, count, reads) = unsafe {
        (
            path::Wire::at(b.request as *const u8),
            std::slice::from_raw_parts(b.columns as *const *const *const path::Section, b.columns_len as usize),
            std::slice::from_raw_parts_mut(b.out as *mut [i32; path::OUT_INTS], path::MAX_PATH),
            &mut *(b.reads as *mut u64),
            std::slice::from_raw_parts_mut((b.reads + 8) as *mut path::Read, path::MAX_READS),
        )
    };
    *count = 0;
    let world = path::World { states, columns };
    match find(request, &world, out, reads) {
        Ok(found) => {
            *count = found.reads as u64;
            b.answer = found.nodes as i32 | (found.reached as i32) << 16;
            OK
        }
        Err(path::Stop::Missing(x, y, z)) => {
            out[0][..3].copy_from_slice(&[x, y, z]);
            b.answer = -2;
            MISSING
        }
        Err(path::Stop::Java(why)) => {
            out[0][0] = why;
            b.answer = -3;
            JAVA
        }
    }
}


#[cfg(test)]
mod tests {
    use super::*;
    use crate::path::{Read, Request, Section, State};
    use std::sync::atomic::Ordering::{Relaxed, Release, SeqCst};
    use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU64, AtomicUsize};
    use std::sync::Arc;

    struct Rng(u64);
    impl Rng {
        fn next(&mut self) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0
        }
        fn below(&mut self, n: u64) -> u64 {
            self.next() % n
        }
    }

    fn state(raw: u8, collision: u8, floor: f64) -> State {
        State { raw, adjacent: 254, collision, flags: 0, boxes: 0, floor, shape: std::ptr::null(), unused: [0; 2] }
    }

    fn table(n: usize) -> Vec<State> {
        (0..n).map(|i| if i == 0 { state(1, 0, 0.0) } else { state(0, 1, 1.0) }).collect()
    }

    fn section(generation: u32, fill: impl Fn(usize) -> u16) -> Box<Section> {
        let states = std::array::from_fn(|i| AtomicU16::new(fill(i)));
        Box::new(Section { version: AtomicU64::new(1), generation: AtomicU32::new(generation), wide: AtomicU32::new(0), states })
    }

    struct World {
        sections: Vec<Box<Section>>,
        lists: Vec<Vec<*const Section>>,
        columns: Vec<*const *const Section>,
        chunk: [i32; 2],
        min_y: i32,
        count: i32,
    }

    impl World {
        fn new(rng: &mut Rng, chunk: [i32; 2], min_y: i32, count: i32, ids: u64) -> World {
            let mut sections = Vec::new();
            for _ in 0..4 * count {
                let seed = rng.next();
                sections.push(section(1, |i| ((seed.wrapping_mul(i as u64 + 1) >> 20) % ids) as u16));
            }
            let lists: Vec<Vec<*const Section>> =
                (0..4).map(|c| (0..count as usize).map(|s| &*sections[c * count as usize + s] as *const Section).collect()).collect();
            let columns = lists.iter().map(|l| l.as_ptr()).collect();
            World { sections, lists, columns, chunk, min_y, count }
        }

        fn at(&self, x: i32, y: i32, z: i32) -> u16 {
            let (cx, cz) = ((x >> 4) - self.chunk[0], (z >> 4) - self.chunk[1]);
            let h = y - self.min_y;
            let s = &self.sections[((cx * 2 + cz) * self.count + (h >> 4)) as usize];
            s.states[((h & 15) << 8 | (z & 15) << 4 | (x & 15)) as usize].load(SeqCst)
        }

        fn section_of(&self, x: i32, y: i32, z: i32) -> &Section {
            let (cx, cz) = ((x >> 4) - self.chunk[0], (z >> 4) - self.chunk[1]);
            &self.sections[((cx * 2 + cz) * self.count + ((y - self.min_y) >> 4)) as usize]
        }
    }

    struct Out {
        states: Vec<u16>,
        reads: Vec<u64>,
    }

    fn body(w: &World, origin: [i32; 3], size: [u8; 3], out: &mut Out) -> SlabBody {
        out.states = vec![0xFFFF; size.iter().map(|s| *s as usize).product()];
        out.reads = vec![0; 1 + 2 * MAX_SLAB_READS];
        SlabBody {
            origin,
            size,
            reserved: 0,
            chunk: w.chunk,
            dims: [2, 2],
            min_y: w.min_y,
            sections: w.count,
            columns: w.columns.as_ptr() as u64,
            out: out.states.as_mut_ptr() as u64,
            reads: out.reads.as_mut_ptr() as u64,
            generation: 1,
            reserved2: 0,
        }
    }

    fn reads_of(out: &Out) -> Vec<SlabRead> {
        let n = out.reads[0] as u32 as usize;
        (0..n).map(|i| SlabRead { copy: out.reads[1 + 2 * i], version: out.reads[2 + 2 * i] }).collect()
    }

    fn random_slab(rng: &mut Rng, w: &World) -> ([i32; 3], [u8; 3]) {
        let size = [1 + rng.below(8) as u8, 1 + rng.below(8) as u8, 1 + rng.below(8) as u8];
        let x = w.chunk[0] * 16 + rng.below(32 - size[0] as u64 + 1) as i32;
        let z = w.chunk[1] * 16 + rng.below(32 - size[2] as u64 + 1) as i32;
        let y = w.min_y + rng.below(16 * w.count as u64 - size[1] as u64 + 1) as i32;
        ([x, y, z], size)
    }

    #[test]
    fn layout_is_the_documented_one() {
        assert_eq!(std::mem::offset_of!(SlabBody, chunk), 16);
        assert_eq!(std::mem::offset_of!(SlabBody, dims), 24);
        assert_eq!(std::mem::offset_of!(SlabBody, min_y), 32);
        assert_eq!(std::mem::offset_of!(SlabBody, columns), 40);
        assert_eq!(std::mem::offset_of!(SlabBody, out), 48);
        assert_eq!(std::mem::offset_of!(SlabBody, reads), 56);
        assert_eq!(std::mem::offset_of!(SlabBody, generation), 64);
        assert_eq!(std::mem::offset_of!(PathBody, out), 24);
        assert_eq!(std::mem::offset_of!(PathBody, reads), 32);
        assert_eq!(std::mem::offset_of!(PathBody, answer), 40);
        assert_eq!(std::mem::offset_of!(Header, items), 16);
        assert_eq!(std::mem::offset_of!(Section, states), 16);
        assert_eq!(SLAB_ITEM, 88);
        assert_eq!(PATH_ITEM, 64);
    }

    #[test]
    fn slabs_equal_the_reference_reader() {
        let mut rng = Rng(0x9E37_79B9_7F4A_7C15);
        let states = table(300);
        for round in 0..2000 {
            let chunk = [rng.below(9) as i32 - 4, rng.below(9) as i32 - 4];
            let min_y = [-64, 0, -16][round % 3];
            let count = 1 + rng.below(4) as i32;
            let w = World::new(&mut rng, chunk, min_y, count, 300);
            let (o, size) = random_slab(&mut rng, &w);
            let mut out = Out { states: vec![], reads: vec![] };
            let b = body(&w, o, size, &mut out);
            // SAFETY: the body points into `w` and `out`, alive here.
            assert_eq!(unsafe { slab(&b, &states) }, OK, "round {round}");
            let mut i = 0;
            let mut wanted: Vec<u64> = Vec::new();
            for y in o[1]..o[1] + size[1] as i32 {
                for z in o[2]..o[2] + size[2] as i32 {
                    for x in o[0]..o[0] + size[0] as i32 {
                        assert_eq!(out.states[i], w.at(x, y, z), "round {round} at {x} {y} {z}");
                        let s = w.section_of(x, y, z) as *const Section as u64;
                        if !wanted.contains(&s) {
                            wanted.push(s);
                        }
                        i += 1;
                    }
                }
            }
            let got: Vec<u64> = reads_of(&out).iter().map(|r| r.copy).collect();
            assert_eq!(got, wanted, "round {round}: each section once, in first-read order");
            assert!(reads_of(&out).iter().all(|r| r.version == 1));
        }
    }

    #[test]
    fn whatever_is_missing_makes_the_whole_slab_missing() {
        let mut rng = Rng(77);
        let states = table(300);
        let w = World::new(&mut rng, [0, 0], 0, 2, 300);
        let mut out = Out { states: vec![], reads: vec![] };
        let mut b = body(&w, [14, 14, 14], [4, 4, 4], &mut out);
        // SAFETY (all calls below): the body points into `w`, `out` and the local arrays, alive here.
        assert_eq!(unsafe { slab(&b, &states) }, OK);
        assert_eq!(reads_of(&out).len(), 8, "2 x 2 chunks, 2 sections");
        b.origin = [14, -1, 14];
        assert_eq!(unsafe { slab(&b, &states) }, MISSING);
        b.origin = [14, 29, 14];
        assert_eq!(unsafe { slab(&b, &states) }, MISSING);
        b.origin = [30, 4, 14];
        assert_eq!(unsafe { slab(&b, &states) }, MISSING);
        b.origin = [-1, 4, 14];
        assert_eq!(unsafe { slab(&b, &states) }, MISSING);
        b.origin = [14, 14, 14];
        b.generation = 2;
        assert_eq!(unsafe { slab(&b, &states) }, MISSING);
        b.generation = 1;
        let mut lists = w.lists.clone();
        lists[3][1] = std::ptr::null();
        let columns: Vec<*const *const Section> = lists.iter().map(|l| l.as_ptr()).collect();
        b.columns = columns.as_ptr() as u64;
        assert_eq!(unsafe { slab(&b, &states) }, MISSING);
        let none = [columns[0], columns[1], columns[2], std::ptr::null()];
        b.columns = none.as_ptr() as u64;
        assert_eq!(unsafe { slab(&b, &states) }, MISSING);
        assert_eq!(out.reads[0] as u32, 0, "no read set for a missing slab");
        b.columns = w.columns.as_ptr() as u64;
        assert_eq!(unsafe { slab(&b, &table(5)) }, JAVA);
        for size in [[0, 1, 1], [9, 1, 1], [1, 1, 9]] {
            b.size = size;
            assert_eq!(unsafe { slab(&b, &states) }, JAVA);
        }
    }

    fn header(items: &mut [u64], count: u32) -> Header {
        Header { magic: MAGIC, version: VERSION, count, reserved: 0, items: items.as_mut_ptr() as u64, reserved2: 0 }
    }

    fn put<T>(memory: &mut [u64], word: usize, kind: u32, body: T) -> usize {
        let size = (ITEM_HEAD + std::mem::size_of::<T>()) as u32;
        // SAFETY: `memory` has room (the tests make it large enough); u64 alignment covers both.
        unsafe {
            let at = memory.as_mut_ptr().add(word) as *mut u8;
            std::ptr::write(at as *mut ItemHead, ItemHead { kind, status: 99, size, reserved: 0 });
            std::ptr::write(at.add(ITEM_HEAD) as *mut T, body);
        }
        word + size as usize / 8
    }

    fn status(memory: &[u64], word: usize) -> i32 {
        // SAFETY: an item header was written there.
        unsafe { (*(memory.as_ptr().add(word) as *const ItemHead)).status }
    }

    fn no_path() -> impl FnMut(path::Wire, &path::World, &mut [[i32; path::OUT_INTS]], &mut [Read]) -> Result<path::Found, path::Stop> {
        |_, _, _, _| panic!("no path item here")
    }

    #[test]
    fn batch_header_and_items_are_checked_first() {
        let states = table(300);
        let mut rng = Rng(5);
        let w = World::new(&mut rng, [0, 0], 0, 1, 300);
        let mut outs: Vec<Out> = (0..33).map(|_| Out { states: vec![], reads: vec![] }).collect();
        let mut memory = vec![0u64; 33 * 11];
        let mut word = 0;
        let mut starts = Vec::new();
        for out in outs.iter_mut() {
            starts.push(word);
            let b = body(&w, [1, 1, 1], [3, 4, 3], out);
            word = put(&mut memory, word, KIND_SLAB, b);
        }
        let mut find = no_path();
        // SAFETY (all calls below): the batch points into `memory`, whose bodies point into `w` and `outs`.
        unsafe {
            let mut h = header(&mut memory, 33);
            assert_eq!(run(&mut h, &states, &mut find), TOO_MANY);
            h.count = 32;
            h.magic = 1;
            assert_eq!(run(&mut h, &states, &mut find), BAD_MAGIC);
            h.magic = MAGIC;
            h.version = 2;
            assert_eq!(run(&mut h, &states, &mut find), BAD_VERSION);
            h.version = VERSION;
            assert_eq!(status(&memory, starts[0]), 99, "nothing ran yet");
            assert_eq!(run(&mut h, &states, &mut find), 0);
            assert!((0..32).all(|i| status(&memory, starts[i]) == OK));
            assert_eq!(status(&memory, starts[32]), 99, "only count items");
            assert!(outs[31].states.iter().zip(&outs[0].states).all(|(a, b)| a == b));
            *(memory.as_mut_ptr().add(starts[5]) as *mut u32) = 7;
            assert_eq!(run(&mut h, &states, &mut find), BAD_ITEM);
            assert_eq!(status(&memory, starts[0]), NOT_RUN);
            *(memory.as_mut_ptr().add(starts[5]) as *mut u32) = KIND_SLAB;
            *(memory.as_mut_ptr().add(starts[2]) as *mut u32).add(2) = 16;
            assert_eq!(run(&mut h, &states, &mut find), BAD_ITEM);
            h.count = 0;
            assert_eq!(run(&mut h, &states, &mut find), 0);
        }
    }

    fn request() -> Request {
        let default_malus =
            [-1., 0., 0., 0., 0., -1., 0., -1., -1., 8., 8., 0., -1., 8., 16., 8., -1., 0., -1., -1., 4., -1., 8., 0., 0.];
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
            rail: 11,
            min_y: 0,
            sections: 1,
            chunk: [0, 0],
            chunks: [1, 1],
            start: [2, 1, 2],
            start_type: 2,
            target: [12, 1, 2],
            generation: 1,
        }
    }

    #[test]
    fn path_items_answer_as_the_path_call() {
        let states = [state(1, 0, 0.0), state(0, 1, 1.0)];
        let s = section(1, |i| {
            let (x, y, z) = (i & 15, i >> 8, i >> 4 & 15);
            (y == 0 || x == 6 && z != 8 && y < 3) as u16
        });
        let list = [&*s as *const Section];
        let columns = [list.as_ptr()];
        let q = request();
        let world = path::World { states: &states, columns: &columns };
        let (mut out, mut reads) = (vec![[0; path::OUT_INTS]; path::MAX_PATH], vec![Read { column: 0, section: 0, version: 0 }; path::MAX_READS]);
        let direct = path::find(&q, &world, &mut path::Scratch::new(), &mut out, &mut reads).unwrap();

        let mut batch_out = vec![[0i32; path::OUT_INTS]; path::MAX_PATH];
        let mut batch_reads = vec![0u64; 1 + 2 * path::MAX_READS];
        let mut memory = vec![0u64; 32];
        let mut q2 = request();
        let item = |q: &mut Request, out: &mut Vec<[i32; path::OUT_INTS]>, reads: &mut Vec<u64>| PathBody {
            request: q as *mut Request as u64,
            columns: columns.as_ptr() as u64,
            columns_len: 1,
            reserved: 0,
            out: out.as_mut_ptr() as u64,
            reads: reads.as_mut_ptr() as u64,
            answer: 12345,
            reserved2: 0,
        };
        let next = put(&mut memory, 0, KIND_PATH, item(&mut q2, &mut batch_out, &mut batch_reads));
        let mut q3 = Request { generation: 2, ..request() };
        let (mut out3, mut reads3) = (vec![[0i32; path::OUT_INTS]; path::MAX_PATH], vec![0u64; 1 + 2 * path::MAX_READS]);
        put(&mut memory, next, KIND_PATH, item(&mut q3, &mut out3, &mut reads3));
        let mut scratch = path::Scratch::new();
        let mut find = |q: path::Wire, w: &path::World, o: &mut [[i32; path::OUT_INTS]], r: &mut [Read]| path::find_wire(q, w, &mut scratch, o, r);
        // SAFETY: all addresses point to the vectors above, alive here.
        unsafe {
            let mut h = header(&mut memory, 2);
            assert_eq!(run(&mut h, &states, &mut find), 0);
            let b = &*(memory.as_ptr().add(2) as *const PathBody);
            assert_eq!(status(&memory, 0), OK);
            assert_eq!(b.answer, direct.nodes as i32 | (direct.reached as i32) << 16);
            assert_eq!(batch_out[..direct.nodes], out[..direct.nodes]);
            assert_eq!(batch_reads[0] as usize, direct.reads);
            assert_eq!(batch_reads[2], reads[0].version);
            let b3 = &*(memory.as_ptr().add(next + 2) as *const PathBody);
            assert_eq!(status(&memory, next), MISSING, "old generation");
            assert_eq!(b3.answer, -2);
        }
        assert!(direct.reached && direct.nodes > 10);
    }

    fn write(s: &Section, at: usize, id: u16, version: &AtomicU64) {
        s.states[at].store(id, SeqCst);
        s.version.store(version.fetch_add(1, Relaxed) + 1, Release);
    }

    #[test]
    fn a_concurrent_writer_never_slips_past_the_read_set() {
        let mut rng = Rng(0xC0FFEE);
        let world = Arc::new(World::new(&mut rng, [-1, 2], -16, 2, 64));
        struct Shared(Arc<World>);
        // SAFETY: the sections are atomics and live as long as the Arc; the raw pointers only point into it.
        unsafe impl Send for Shared {}
        unsafe impl Sync for Shared {}
        let shared = Arc::new(Shared(world.clone()));
        let stop = Arc::new(AtomicBool::new(false));
        let version = Arc::new(AtomicU64::new(1));
        let writes = Arc::new(AtomicUsize::new(0));
        let seq = Arc::new(AtomicU64::new(0));
        let writer = {
            let (shared, stop, version, writes, seq) = (shared.clone(), stop.clone(), version.clone(), writes.clone(), seq.clone());
            std::thread::spawn(move || {
                let w = &shared.0;
                let mut rng = Rng(42);
                while !stop.load(Relaxed) {
                    let s = &w.sections[rng.below(w.sections.len() as u64) as usize];
                    seq.fetch_add(1, SeqCst);
                    if rng.below(64) == 0 {
                        s.generation.store(0, SeqCst);
                        s.version.store(version.fetch_add(1, Relaxed) + 1, SeqCst);
                        for _ in 0..64 {
                            s.states[rng.below(4096) as usize].store(rng.below(64) as u16, SeqCst);
                        }
                        s.version.store(version.fetch_add(1, Relaxed) + 1, SeqCst);
                        s.generation.store(1, SeqCst);
                    } else {
                        write(s, rng.below(4096) as usize, rng.below(64) as u16, &version);
                    }
                    seq.fetch_add(1, SeqCst);
                    writes.fetch_add(1, Relaxed);
                }
            })
        };
        let readers: Vec<_> = (0..3)
            .map(|t| {
                let (shared, seq) = (shared.clone(), seq.clone());
                std::thread::spawn(move || {
                    let w = &shared.0;
                    let states = table(64);
                    let mut rng = Rng(1000 + t);
                    let (mut valid, mut changed, mut missing) = (0u32, 0u32, 0u32);
                    for _ in 0..40_000 {
                        let (o, size) = random_slab(&mut rng, w);
                        let mut out = Out { states: vec![], reads: vec![] };
                        let b = body(w, o, size, &mut out);
                        // SAFETY: the body points into `w` and `out`, alive here.
                        match unsafe { slab(&b, &states) } {
                            OK => {}
                            MISSING => {
                                missing += 1;
                                continue;
                            }
                            other => panic!("status {other}"),
                        }
                        let mut reference = Vec::with_capacity(out.states.len());
                        for y in o[1]..o[1] + size[1] as i32 {
                            for z in o[2]..o[2] + size[2] as i32 {
                                for x in o[0]..o[0] + size[0] as i32 {
                                    reference.push(w.at(x, y, z));
                                }
                            }
                        }
                        if seq.load(SeqCst) % 2 == 1 {
                            changed += 1;
                            continue;
                        }
                        // SAFETY: the copies of the read set are sections of `w`.
                        let holds = reads_of(&out).iter().all(|r| unsafe { (*(r.copy as *const Section)).version.load(Acquire) } == r.version);
                        if holds {
                            assert_eq!(out.states, reference, "a change slipped past the read set");
                            valid += 1;
                        } else {
                            changed += 1;
                        }
                    }
                    (valid, changed, missing)
                })
            })
            .collect();
        let totals: Vec<(u32, u32, u32)> = readers.into_iter().map(|r| r.join().unwrap()).collect();
        stop.store(true, Relaxed);
        writer.join().unwrap();
        let (valid, changed, missing) = totals.iter().fold((0, 0, 0), |a, t| (a.0 + t.0, a.1 + t.1, a.2 + t.2));
        eprintln!("concurrent writer: {} writes, {valid} valid, {changed} changed, {missing} missing", writes.load(Relaxed));
        assert!(valid > 1000, "the test must see valid slabs");
        assert!(changed > 100, "and slabs whose read set changed");
        let _ = &world;
    }

    #[test]
    fn a_copy_left_out_of_date_never_passes_the_read_set() {
        const MARK: u64 = 1 << 62;
        let mut rng = Rng(0xBADC0DE);
        let world = Arc::new(World::new(&mut rng, [3, -2], 0, 1, 64));
        struct Shared(Arc<World>);
        // SAFETY: as in a_concurrent_writer_never_slips_past_the_read_set.
        unsafe impl Send for Shared {}
        unsafe impl Sync for Shared {}
        let shared = Arc::new(Shared(world.clone()));
        let stop = Arc::new(AtomicBool::new(false));
        let version = Arc::new(AtomicU64::new(1));
        let marks = Arc::new(AtomicUsize::new(0));
        let writer = {
            let (shared, stop, version, marks) = (shared.clone(), stop.clone(), version.clone(), marks.clone());
            std::thread::spawn(move || {
                let w = &shared.0;
                let mut rng = Rng(7);
                let mark = |s: &Section| {
                    s.generation.store(0, SeqCst);
                    s.version.store((version.fetch_add(1, Relaxed) + 1) | MARK, SeqCst);
                };
                while !stop.load(Relaxed) {
                    let s = &w.sections[rng.below(w.sections.len() as u64) as usize];
                    let at = rng.below(4096) as usize;
                    let id = rng.below(64) as u16;
                    if s.generation.load(SeqCst) == 0 {
                        if rng.below(2) == 0 {
                            mark(s);
                            for _ in 0..64 {
                                s.states[rng.below(4096) as usize].store(rng.below(64) as u16, SeqCst);
                            }
                            s.version.store(version.fetch_add(1, Relaxed) + 1, SeqCst);
                            s.generation.store(1, SeqCst);
                        }
                    } else if rng.below(2) == 0 {
                        mark(s);
                        marks.fetch_add(1, Relaxed);
                    } else {
                        write(s, at, id, &version);
                    }
                }
            })
        };
        let readers: Vec<_> = (0..3)
            .map(|t| {
                let shared = shared.clone();
                std::thread::spawn(move || {
                    let w = &shared.0;
                    let states = table(64);
                    let mut rng = Rng(5000 + t);
                    let (mut ok, mut stale) = (0u32, 0u32);
                    let start = std::time::Instant::now();
                    while start.elapsed() < std::time::Duration::from_millis(1500) {
                        let (o, size) = random_slab(&mut rng, w);
                        let mut out = Out { states: vec![], reads: vec![] };
                        let b = body(w, o, size, &mut out);
                        // SAFETY: the body points into `w` and `out`, alive here.
                        if unsafe { slab(&b, &states) } != OK {
                            continue;
                        }
                        ok += 1;
                        // SAFETY: the copies of the read set are sections of `w`.
                        let held = |r: &SlabRead| unsafe { (*(r.copy as *const Section)).version.load(SeqCst) } == r.version;
                        stale += reads_of(&out).iter().filter(|r| r.version & MARK != 0 && held(r)).count() as u32;
                    }
                    (ok, stale)
                })
            })
            .collect();
        let totals: Vec<(u32, u32)> = readers.into_iter().map(|r| r.join().unwrap()).collect();
        stop.store(true, Relaxed);
        writer.join().unwrap();
        let (ok, stale) = totals.iter().fold((0, 0), |a, t| (a.0 + t.0, a.1 + t.1));
        eprintln!("out-of-date copies: {} marks, {ok} filled, {stale} held over a mark", marks.load(Relaxed));
        assert!(ok > 1000, "the test must see filled slabs");
        assert_eq!(stale, 0, "a slab's read set held over a copy marked out of date");
        let _ = &world;
    }
}
