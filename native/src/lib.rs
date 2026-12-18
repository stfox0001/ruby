//! Native half of the rustcore mod. Only primitives cross the JNI boundary.
mod boxes;
#[cfg(not(feature = "dump"))]
mod density;
#[cfg(feature = "dump")]
pub mod density;
#[cfg(feature = "dump")]
pub mod dump;
#[cfg(not(feature = "dump"))]
mod path;
#[cfg(feature = "dump")]
pub mod path;
mod settled;
#[cfg(not(feature = "dump"))]
mod look;
#[cfg(feature = "dump")]
pub mod look;

use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};

/// Must equal `NativeLib.ABI` on the Java side.
pub const ABI: i32 = 5;

#[no_mangle]
pub extern "system" fn Java_rustcore_NativeLib_abi(_env: *mut c_void, _class: *mut c_void) -> i32 {
    ABI
}

/// Marks settled fluid positions in a request buffer. Returns 0 or a negative error code.
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_scan(
    _env: *mut c_void,
    _class: *mut c_void,
    address: i64,
    length: i32,
) -> i32 {
    if address == 0 || address % 8 != 0 || length <= 0 {
        return -1;
    }
    // SAFETY: the caller owns `length` bytes at `address`; checked non-null and aligned above.
    let buffer = unsafe { std::slice::from_raw_parts_mut(address as *mut u8, length as usize) };
    match catch_unwind(AssertUnwindSafe(|| settled::scan(buffer))) {
        Ok(Some(())) => 0,
        Ok(None) => -2,
        Err(_) => -3,
    }
}

/// Finds boxes overlapping a query box. Returns count or a negative error code.
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_boxes(
    _env: *mut c_void,
    _class: *mut c_void,
    table: i64,
    capacity: i32,
    rows: i32,
    out: i64,
    min_x: f64,
    min_y: f64,
    min_z: f64,
    max_x: f64,
    max_y: f64,
    max_z: f64,
) -> i32 {
    if table == 0 || table % 8 != 0 || out == 0 || out % 4 != 0 || rows < 0 || capacity < rows {
        return -1;
    }
    // SAFETY: the caller owns both blocks; checked non-null and aligned above.
    let (table, out) = unsafe {
        (
            std::slice::from_raw_parts(table as *const f64, capacity as usize * boxes::COLUMNS),
            std::slice::from_raw_parts_mut(out as *mut u32, rows as usize),
        )
    };
    let query = [min_x, min_y, min_z, max_x, max_y, max_z];
    match catch_unwind(AssertUnwindSafe(|| boxes::find(table, capacity as usize, rows as usize, &query, out))) {
        Ok(Some(count)) => count as i32,
        Ok(None) => -2,
        Err(_) => -3,
    }
}

thread_local! {
    static SCRATCH: std::cell::RefCell<path::Scratch> = std::cell::RefCell::new(path::Scratch::new());
}

/// Finds one path: returns node count (+ 65536 if reached), -2 if a section is missing, or -3 for Java fallback.
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_path(
    _env: *mut c_void,
    _class: *mut c_void,
    request: i64,
    states: i64,
    states_len: i32,
    columns: i64,
    columns_len: i32,
    out: i64,
    reads: i64,
) -> i32 {
    if [request, states, columns, out, reads].iter().any(|a| *a == 0 || a % 8 != 0) || states_len < 1 || columns_len < 1 {
        return -1;
    }
    // SAFETY: the caller owns all five blocks; checked non-null and aligned above.
    let (request, world, out, count, reads) = unsafe {
        (
            path::Wire::at(request as *const u8),
            path::World {
                states: std::slice::from_raw_parts(states as *const path::State, states_len as usize),
                columns: std::slice::from_raw_parts(columns as *const *const *const path::Section, columns_len as usize),
            },
            std::slice::from_raw_parts_mut(out as *mut [i32; path::OUT_INTS], path::MAX_PATH),
            &mut *(reads as *mut u64),
            std::slice::from_raw_parts_mut((reads + 8) as *mut path::Read, path::MAX_READS),
        )
    };
    let answer = catch_unwind(AssertUnwindSafe(|| {
        SCRATCH.with(|s| path::find_wire(request, &world, &mut s.borrow_mut(), out, reads))
    }));
    match answer {
        Ok(Ok(found)) => {
            *count = found.reads as u64;
            #[cfg(feature = "dump")]
            {
                use std::sync::atomic::{AtomicU32, Ordering::Relaxed};
                static SEEN: AtomicU32 = AtomicU32::new(0);
                if let (path::Wire::V1201(request), 0) = (request, SEEN.fetch_add(1, Relaxed) % 20) {
                    if let Ok(mut f) = std::fs::OpenOptions::new().append(true).create(true).open("rustcore-searches.bin") {
                        // SAFETY: the same pointers that the search just used.
                        let _ = unsafe { dump::write(&mut f, request, &world, &reads[..found.reads], &out[..found.nodes], found.reached) };
                    }
                }
            }
            found.nodes as i32 | (found.reached as i32) << 16
        }
        Ok(Err(path::Stop::Missing(x, y, z))) => {
            out[0][..3].copy_from_slice(&[x, y, z]);
            -2
        }
        Ok(Err(path::Stop::Java(why))) => {
            out[0][0] = why;
            -3
        }
        Err(_) => -4,
    }
}

#[no_mangle]
pub extern "system" fn Java_rustcore_NativeLib_pathRequestSize(_env: *mut c_void, _class: *mut c_void) -> i32 {
    std::mem::size_of::<path::Request>() as i32
}

#[no_mangle]
pub extern "system" fn Java_rustcore_NativeLib_pathRequestSize1211(_env: *mut c_void, _class: *mut c_void) -> i32 {
    std::mem::size_of::<path::Request1211>() as i32
}

/// Loads terrain density formulas for a dimension; returns a handle valid until `terrainFree`, or 0.
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_terrainLoad(_env: *mut c_void, _class: *mut c_void, words: i64, length: i32) -> i64 {
    if words == 0 || words % 8 != 0 || length <= 0 {
        return 0;
    }
    // SAFETY: the caller owns `length` longs at `words`; checked non-null and aligned above.
    let words = unsafe { std::slice::from_raw_parts(words as *const u64, length as usize) };
    match catch_unwind(|| density::Program::load(words)) {
        Ok(Some(program)) => Box::into_raw(Box::new(program)) as i64,
        _ => 0,
    }
}

/// Frees a handle returned by `terrainLoad` (0 is ignored).
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_terrainFree(_env: *mut c_void, _class: *mut c_void, program: i64) {
    if program != 0 {
        // SAFETY: made by Box::into_raw in terrainLoad, freed once, unused from now on (caller's promise).
        density::free(unsafe { Box::from_raw(program as *mut density::Program) });
    }
}

/// Evaluates a terrain formula at one block (returns NaN on failure).
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_terrainAt(
    _env: *mut c_void,
    _class: *mut c_void,
    program: i64,
    node: i32,
    x: i32,
    y: i32,
    z: i32,
    area_x: i32,
    area_z: i32,
    area_size: i32,
) -> f64 {
    // SAFETY: Java frees a program only after its server stopped, when nobody calls with it any more.
    let program = unsafe { &*(program as *const density::Program) };
    let area = density::Area { x: area_x, z: area_z, size: area_size };
    catch_unwind(AssertUnwindSafe(|| program.at(node as u32, [x, y, z], area))).unwrap_or(f64::NAN)
}

/// Evaluates a terrain formula at `count` blocks (explicit points if `step == 0`, else vertical column).
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_terrainFill(
    _env: *mut c_void,
    _class: *mut c_void,
    program: i64,
    node: i32,
    points: i64,
    count: i32,
    step: i32,
    area_x: i32,
    area_z: i32,
    area_size: i32,
    out: i64,
) -> i32 {
    if points == 0 || points % 4 != 0 || out == 0 || out % 8 != 0 || count <= 0 {
        return -1;
    }
    let given = if step == 0 { count as usize } else { 1 };
    // SAFETY: Java frees a program only after its server stopped; the buffers belong to the caller and were checked above.
    let (program, points, out) = unsafe {
        (
            &*(program as *const density::Program),
            std::slice::from_raw_parts(points as *const [i32; 3], given),
            std::slice::from_raw_parts_mut(out as *mut f64, count as usize),
        )
    };
    let area = density::Area { x: area_x, z: area_z, size: area_size };
    let done = catch_unwind(AssertUnwindSafe(|| {
        if step == 0 {
            program.points(node as u32, points, area, out);
        } else {
            program.column(node as u32, points[0], step, area, out);
        }
    }));
    if done.is_ok() {
        0
    } else {
        -2
    }
}

/// Finds the highest y from `top` down to `bottom` by `step` where a formula exceeds `limit` (`i32::MAX` if none).
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_terrainHighest(
    _env: *mut c_void,
    _class: *mut c_void,
    program: i64,
    node: i32,
    x: i32,
    z: i32,
    top: i32,
    bottom: i32,
    step: i32,
    limit: f64,
    area_x: i32,
    area_z: i32,
    area_size: i32,
) -> i32 {
    if step <= 0 {
        return i32::MIN;
    }
    // SAFETY: Java frees a program only after its server stopped, when nobody calls with it any more.
    let program = unsafe { &*(program as *const density::Program) };
    let area = density::Area { x: area_x, z: area_z, size: area_size };
    let found = catch_unwind(AssertUnwindSafe(|| program.highest(node as u32, [x, z], [top, bottom, step], area, limit)));
    found.map_or(i32::MIN, |y| y.unwrap_or(i32::MAX))
}


#[no_mangle]
pub extern "system" fn Java_rustcore_NativeLib_lookAbi(_env: *mut c_void, _class: *mut c_void) -> i64 {
    look::LOOK_ABI
}

/// Evaluates a look-ahead batch concurrently from any thread; returns 0 or a negative batch status.
#[no_mangle]
pub unsafe extern "system" fn Java_rustcore_NativeLib_look(_env: *mut c_void, _class: *mut c_void, batch: i64, states: i64, states_len: i32) -> i32 {
    if batch == 0 || batch % 8 != 0 || states == 0 || states % 8 != 0 || states_len < 1 {
        return look::BAD_MAGIC;
    }
    // SAFETY: the caller owns the table; checked non-null and aligned above.
    let states = unsafe { std::slice::from_raw_parts(states as *const path::State, states_len as usize) };
    let mut find = |q: path::Wire, w: &path::World, out: &mut [[i32; path::OUT_INTS]], reads: &mut [path::Read]| {
        catch_unwind(AssertUnwindSafe(|| SCRATCH.with(|s| path::find_wire(q, w, &mut s.borrow_mut(), out, reads)))).unwrap_or(Err(path::Stop::Java(-4)))
    };
    // SAFETY: the caller's promise.
    catch_unwind(AssertUnwindSafe(|| unsafe { look::run(batch as *mut look::Header, states, &mut find) })).unwrap_or(-5)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terrain_programs_can_be_freed() {
        let null = std::ptr::null_mut();
        // SAFETY: 0 is ignored.
        unsafe { Java_rustcore_NativeLib_terrainFree(null, null, 0) };
        for i in 0..10_000 {
            let words = [16u64, (i as f64).to_bits()];
            // SAFETY: `words` lives during the calls; each handle is used, then freed once and never used again.
            unsafe {
                let program = Java_rustcore_NativeLib_terrainLoad(null, null, words.as_ptr() as i64, words.len() as i32);
                assert_ne!(program, 0);
                assert_eq!(Java_rustcore_NativeLib_terrainAt(null, null, program, 0, 1, 2, 3, 0, 0, -1), i as f64);
                Java_rustcore_NativeLib_terrainFree(null, null, program);
            }
        }
    }
}
