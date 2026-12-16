//! Test only (feature `dump`): records real searches to a file and plays them again without a server.
use crate::path::{find, Read, Request, Scratch, Section, State, Stop, World, MAX_PATH, MAX_READS, OUT_INTS};
use std::fs::File;
use std::io::{self, Write};
use std::mem::{size_of, MaybeUninit};
use std::sync::atomic::Ordering::Relaxed;

/// # Safety
/// `T` must be plain data.
unsafe fn bytes<T>(t: &[T]) -> &[u8] {
    unsafe { std::slice::from_raw_parts(t.as_ptr().cast(), std::mem::size_of_val(t)) }
}

/// # Safety
/// `T` must be plain data for which every bit pattern is valid.
unsafe fn read<T>(f: &mut impl io::Read, count: usize) -> io::Result<Vec<T>> {
    let mut v: Vec<MaybeUninit<T>> = Vec::with_capacity(count);
    let raw = unsafe { std::slice::from_raw_parts_mut(v.as_mut_ptr().cast::<u8>(), count * size_of::<T>()) };
    raw.fill(0);
    f.read_exact(raw)?;
    unsafe {
        v.set_len(count);
        Ok(std::mem::transmute::<Vec<MaybeUninit<T>>, Vec<T>>(v))
    }
}

/// One search: the request, the table, the sections that it read, and its answer.
///
/// # Safety
/// The pointers in `w` must be valid, as for a search.
pub unsafe fn write(f: &mut impl Write, q: &Request, w: &World, reads: &[Read], answer: &[[i32; OUT_INTS]], reached: bool) -> io::Result<()> {
    unsafe {
        f.write_all(bytes(std::slice::from_ref(q)))?;
        f.write_all(bytes(&[w.states.len() as u64, w.columns.len() as u64, reads.len() as u64, answer.len() as u64, reached as u64]))?;
        f.write_all(bytes(w.states))?;
        for s in w.states.iter().filter(|s| !s.shape.is_null()) {
            f.write_all(bytes(std::slice::from_raw_parts(s.shape.cast::<f64>(), s.numbers())))?;
        }
        f.write_all(bytes(reads))?;
        for r in reads.iter().filter(|r| r.version != 0) {
            f.write_all(bytes(std::slice::from_ref(&**(*w.columns.get_unchecked(r.column as usize)).add(r.section as usize))))?;
        }
        f.write_all(bytes(answer))
    }
}

pub struct Recorded {
    pub q: Request,
    states: Vec<State>,
    _shapes: Vec<Vec<f64>>,
    _sections: Vec<Vec<Section>>,
    _columns: Vec<Vec<*const Section>>,
    columns: Vec<*const *const Section>,
    answer: Vec<[i32; OUT_INTS]>,
    reached: bool,
}

pub fn load(file: &str) -> io::Result<Vec<Recorded>> {
    let mut f = io::BufReader::new(File::open(file)?);
    let mut all = Vec::new();
    // SAFETY: all types are plain numbers; pointers are replaced below.
    unsafe {
        while let Ok(mut q) = read::<Request>(&mut f, 1) {
            let q = q.remove(0);
            let n = read::<u64>(&mut f, 5)?;
            let mut states = read::<State>(&mut f, n[0] as usize)?;
            let mut shapes = Vec::new();
            for s in states.iter_mut().filter(|s| !s.shape.is_null()) {
                shapes.push(read::<f64>(&mut f, s.numbers())?);
                s.shape = shapes[shapes.len() - 1].as_ptr().cast();
            }
            let reads = read::<Read>(&mut f, n[2] as usize)?;
            let air = reads.iter().filter(|r| r.version == 0).map(|r| r.column).collect::<Vec<_>>();
            let mut pointers = vec![vec![std::ptr::null(); q.sections as usize]; n[1] as usize];
            let mut sections = Vec::new();
            for r in reads.iter().filter(|r| r.version != 0) {
                sections.push(read::<Section>(&mut f, 1)?);
                let s = &sections[sections.len() - 1][0];
                let wide = s.states.iter().any(|i| states[i.load(Relaxed) as usize].flags & 9 != 0);
                s.wide.store(wide as u32, Relaxed);
                pointers[r.column as usize][r.section as usize] = sections[sections.len() - 1].as_ptr();
            }
            let columns = pointers.iter().enumerate().map(|(i, c)| if air.contains(&(i as u32)) { std::ptr::null() } else { c.as_ptr() }).collect();
            let answer = read(&mut f, n[3] as usize)?;
            all.push(Recorded { q, states, _shapes: shapes, _sections: sections, _columns: pointers, columns, answer, reached: n[4] != 0 });
        }
    }
    Ok(all)
}

impl Recorded {
    /// Searches again. Returns whether the answer is the same.
    pub fn play(&self, s: &mut Scratch, out: &mut [[i32; OUT_INTS]], reads: &mut [Read]) -> Result<bool, Stop> {
        let w = World { states: &self.states, columns: &self.columns };
        let found = find(&self.q, &w, s, out, reads)?;
        Ok(out[..found.nodes] == self.answer[..] && found.reached == self.reached)
    }
}

pub fn buffers() -> (Vec<[i32; OUT_INTS]>, Vec<Read>) {
    (vec![[0; OUT_INTS]; MAX_PATH], vec![Read { column: 0, section: 0, version: 0 }; MAX_READS])
}
