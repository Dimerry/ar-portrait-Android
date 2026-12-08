//! JNI bridge for the vendored TraceAR core.
//!
//! The Java side (`com.dimerry.artrack.TracearNative`) keeps one native
//! `Engine` per camera session and calls it from a single analysis thread.
//! All coordinates follow the core conventions: homographies map marker
//! level-0 pixels to frame level-0 pixels, y grows downward.
//!
//! The result buffer layout is intentionally identical to TraceAR's WASM
//! `Engine.process_*` output so the two runtimes stay easy to compare:
//!
//! ```text
//! [status, h00..h22, nGood, nTotal, quality, poseValid,
//!  qx,qy,qz,qw, tx,ty,tz, vx,vy,vz, wx,wy,wz, posLag, rotLag,
//!  rqx,rqy,rqz,rqw, rtx,rty,rtz, focalRatio]   // 37 doubles
//! ```

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JByteArray, JByteBuffer, JClass, JDoubleArray, JIntArray};
use jni::sys::{jbyteArray, jdouble, jdoubleArray, jint, jintArray, jlong};
use jni::JNIEnv;
use tracear_core::image::GrayImage;
use tracear_core::marker::{compile_marker, load_all, CompileConfig, CompiledMarker};
use tracear_core::pipeline::MarkerStatus;
use tracear_core::session::{Session, SessionConfig, SessionResult};

/// Values per marker in the result buffer. Keep in sync with the Java parser.
const RESULT_STRIDE: usize = 37;

struct Engine {
    session: Session,
    marker_sizes: Vec<(u32, u32)>,
}

impl Engine {
    fn new() -> Self {
        Self {
            session: Session::new(SessionConfig::default()),
            marker_sizes: Vec::new(),
        }
    }

    fn add(&mut self, marker: CompiledMarker, physical_width: f64) -> u32 {
        let size = (marker.width, marker.height);
        let idx = self.session.add_marker(marker, physical_width);
        // Session keeps markers in insertion order, so the index is stable.
        if self.marker_sizes.len() <= idx {
            self.marker_sizes.resize(idx + 1, (0, 0));
        }
        self.marker_sizes[idx] = size;
        idx as u32
    }
}

fn throw(env: &mut JNIEnv, msg: &str) {
    let _ = env.throw_new("java/lang/IllegalStateException", msg);
}

/// Run a closure without letting a Rust panic take down the Android process.
/// A panic is converted into a Java exception at the call boundary.
fn guarded<T>(env: &mut JNIEnv, f: impl FnOnce() -> Result<T, String>) -> Option<T> {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(v)) => Some(v),
        Ok(Err(e)) => {
            throw(env, &e);
            None
        }
        Err(_) => {
            throw(env, "tracear native panic");
            None
        }
    }
}

unsafe fn engine_mut<'a>(handle: jlong) -> Result<&'a mut Engine, String> {
    if handle == 0 {
        return Err("tracear engine handle is null".into());
    }
    Ok(&mut *(handle as *mut Engine))
}

#[cfg(test)]
fn gray_from_y_plane(y: &[u8], stride: usize, w: usize, h: usize) -> Result<GrayImage, String> {
    if w == 0 || h == 0 {
        return Err("frame dimensions must be positive".into());
    }
    if stride < w || y.len() < stride * (h - 1) + w {
        return Err("y-plane buffer/stride does not match dimensions".into());
    }
    if stride == w {
        return Ok(GrayImage::from_vec(w, h, y[..w * h].to_vec()));
    }
    let mut data = Vec::with_capacity(w * h);
    for row in 0..h {
        let start = row * stride;
        data.extend_from_slice(&y[start..start + w]);
    }
    Ok(GrayImage::from_vec(w, h, data))
}

/// Convert a Y plane directly into a rotated grayscale frame in one pass.
/// This avoids allocating the unrotated image and then copying it again just
/// to rotate. `stride` may include row padding.
fn gray_from_y_plane_rotated(
    y: &[u8],
    stride: usize,
    w: usize,
    h: usize,
    rot: i32,
) -> Result<GrayImage, String> {
    if w == 0 || h == 0 {
        return Err("frame dimensions must be positive".into());
    }
    if stride < w || y.len() < stride * (h - 1) + w {
        return Err("y-plane buffer/stride does not match dimensions".into());
    }
    let rot = ((rot % 360) + 360) % 360;
    match rot {
        90 => {
            // dest (h, w); source (x, y) -> dest (h-1-y, x)
            let mut out = GrayImage::new(h, w);
            for y0 in 0..h {
                let row = &y[y0 * stride..y0 * stride + w];
                let dest_x = h - 1 - y0;
                for x0 in 0..w {
                    out.data[x0 * h + dest_x] = row[x0];
                }
            }
            Ok(out)
        }
        180 => {
            let mut out = GrayImage::new(w, h);
            for y0 in 0..h {
                let row = &y[y0 * stride..y0 * stride + w];
                let dest_y = h - 1 - y0;
                for x0 in 0..w {
                    out.data[dest_y * w + (w - 1 - x0)] = row[x0];
                }
            }
            Ok(out)
        }
        270 => {
            // dest (h, w); source (x, y) -> dest (y, w-1-x)
            let mut out = GrayImage::new(h, w);
            for y0 in 0..h {
                let row = &y[y0 * stride..y0 * stride + w];
                let dest_x = y0;
                for x0 in 0..w {
                    out.data[(w - 1 - x0) * h + dest_x] = row[x0];
                }
            }
            Ok(out)
        }
        _ => {
            if stride == w {
                Ok(GrayImage::from_vec(w, h, y[..w * h].to_vec()))
            } else {
                let mut data = Vec::with_capacity(w * h);
                for row in 0..h {
                    let start = row * stride;
                    data.extend_from_slice(&y[start..start + w]);
                }
                Ok(GrayImage::from_vec(w, h, data))
            }
        }
    }
}

/// Rotate clockwise by `rot` degrees (CameraX `rotationDegrees` convention).
#[cfg(test)]
fn rotate(gray: GrayImage, rot: i32) -> GrayImage {
    let rot = ((rot % 360) + 360) % 360;
    let (w, h) = (gray.w, gray.h);
    match rot {
        90 => {
            let mut out = GrayImage::new(h, w);
            for y in 0..h {
                for x in 0..w {
                    // Clockwise: source (x, y) -> dest (h - 1 - y, x)
                    out.set(h - 1 - y, x, gray.at(x, y));
                }
            }
            out
        }
        180 => {
            let mut out = GrayImage::new(w, h);
            for y in 0..h {
                for x in 0..w {
                    out.set(w - 1 - x, h - 1 - y, gray.at(x, y));
                }
            }
            out
        }
        270 => {
            let mut out = GrayImage::new(h, w);
            for y in 0..h {
                for x in 0..w {
                    // Counter-clockwise: source (x, y) -> dest (y, w - 1 - x)
                    out.set(y, w - 1 - x, gray.at(x, y));
                }
            }
            out
        }
        _ => gray,
    }
}

fn argb_to_gray(argb: &[i32], w: usize, h: usize) -> Result<GrayImage, String> {
    if argb.len() != w * h {
        return Err("argb buffer size does not match width*height".into());
    }
    let mut data = Vec::with_capacity(w * h);
    for &px in argb {
        let p = px as u32;
        let r = (p >> 16) & 0xff;
        let g = (p >> 8) & 0xff;
        let b = p & 0xff;
        // Rec. 601 luma, integer approximation (same formula as the WASM SDK).
        data.push(((r * 77 + g * 150 + b * 29) >> 8) as u8);
    }
    Ok(GrayImage::from_vec(w, h, data))
}

fn encode_results(results: &[SessionResult], focal_ratio: f64, out: &mut Vec<f64>) {
    for r in results {
        out.push(match r.tracking.status {
            MarkerStatus::NotFound => 0.0,
            MarkerStatus::Detected => 1.0,
            MarkerStatus::Tracked => 2.0,
        });
        match &r.tracking.homography {
            Some(h) => {
                for row in 0..3 {
                    for col in 0..3 {
                        out.push(h[(row, col)]);
                    }
                }
            }
            None => out.extend_from_slice(&[0.0; 9]),
        }
        out.push(r.tracking.n_good as f64);
        out.push(r.tracking.n_total as f64);
        out.push(r.tracking.quality as f64);
        match (&r.pose, &r.raw) {
            (Some(p), Some(raw)) => {
                out.push(1.0);
                let q = p.rotation.quaternion();
                out.extend_from_slice(&[q.i, q.j, q.k, q.w]);
                out.extend_from_slice(&[p.translation.x, p.translation.y, p.translation.z]);
                out.extend_from_slice(&[p.velocity.x, p.velocity.y, p.velocity.z]);
                out.extend_from_slice(&[
                    p.angular_velocity.x,
                    p.angular_velocity.y,
                    p.angular_velocity.z,
                ]);
                out.extend_from_slice(&[p.pos_lag_s, p.rot_lag_s]);
                let rq = raw.rotation.quaternion();
                out.extend_from_slice(&[rq.i, rq.j, rq.k, rq.w]);
                out.extend_from_slice(&[raw.translation.x, raw.translation.y, raw.translation.z]);
            }
            _ => out.extend_from_slice(&[0.0; 23]),
        }
        out.push(focal_ratio);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeCreate(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    Box::into_raw(Box::new(Engine::new())) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeDestroy(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let result = catch_unwind(AssertUnwindSafe(|| unsafe {
        drop(Box::from_raw(handle as *mut Engine));
    }));
    if result.is_err() {
        throw(&mut env, "tracear engine destroy panic");
    }
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeReset(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        e.session.reset();
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeSetMaxTracked(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    n: jint,
) {
    let _ = guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        e.session.pipeline.schedule.max_tracked = n.max(0) as usize;
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeSetMaxPerFrame(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    n: jint,
) {
    let _ = guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        e.session.pipeline.schedule.max_per_frame = n.max(1) as usize;
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeSetFocalRatio(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    ratio: jdouble,
) {
    let _ = guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        if ratio > 0.0 {
            e.session.set_focal_ratio(ratio);
        } else {
            e.session.clear_focal_ratio();
        }
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeAddMarker(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    bytes: JByteArray,
    physical_width: jdouble,
) -> jint {
    let data = match env.convert_byte_array(&bytes) {
        Ok(v) => v,
        Err(e) => {
            throw(&mut env, &format!("read marker bytes: {e}"));
            return -1;
        }
    };
    let parsed = guarded(&mut env, || {
        CompiledMarker::from_bytes(&data).map_err(|e| format!("parse marker: {e}"))
    });
    let marker = match parsed {
        Some(m) => m,
        None => return -1,
    };
    let width = if physical_width.is_finite() && physical_width > 0.0 {
        physical_width
    } else {
        1.0
    };
    match guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        Ok(e.add(marker, width) as i32)
    }) {
        Some(v) => v as jint,
        None => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeAddPack(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    bytes: JByteArray,
    physical_widths: JDoubleArray,
) -> jintArray {
    let data = match env.convert_byte_array(&bytes) {
        Ok(v) => v,
        Err(e) => {
            throw(&mut env, &format!("read marker pack: {e}"));
            return std::ptr::null_mut();
        }
    };
    let widths_len = env.get_array_length(&physical_widths).unwrap_or(0).max(0) as usize;
    let mut widths = vec![1.0f64; widths_len];
    if widths_len > 0 {
        if env.get_double_array_region(&physical_widths, 0, &mut widths).is_err() {
            throw(&mut env, "read physical widths failed");
            return std::ptr::null_mut();
        }
    }
    match guarded(&mut env, || {
        let markers = load_all(&data).map_err(|e| format!("parse marker pack: {e}"))?;
        let e = unsafe { engine_mut(handle)? };
        let mut out = Vec::with_capacity(markers.len());
        for (i, m) in markers.into_iter().enumerate() {
            let w = widths.get(i).copied().unwrap_or(1.0);
            out.push(e.add(m, if w.is_finite() && w > 0.0 { w } else { 1.0 }) as i32);
        }
        Ok(out)
    }) {
        Some(indices) => {
            let arr = match env.new_int_array(indices.len() as i32) {
                Ok(a) => a,
                Err(e) => {
                    throw(&mut env, &format!("allocate index array: {e}"));
                    return std::ptr::null_mut();
                }
            };
            if let Err(e) = env.set_int_array_region(&arr, 0, &indices) {
                throw(&mut env, &format!("write index array: {e}"));
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeCompileArgb(
    mut env: JNIEnv,
    _class: JClass,
    argb: JIntArray,
    width: jint,
    height: jint,
) -> jbyteArray {
    let w = width.max(0) as usize;
    let h = height.max(0) as usize;
    if w == 0 || h == 0 {
        throw(&mut env, "marker dimensions must be positive");
        return std::ptr::null_mut();
    }
    let mut pixels = vec![0i32; w * h];
    if let Err(e) = env.get_int_array_region(&argb, 0, &mut pixels) {
        throw(&mut env, &format!("read argb pixels: {e}"));
        return std::ptr::null_mut();
    }
    match guarded(&mut env, || {
        let gray = argb_to_gray(&pixels, w, h)?;
        let marker = compile_marker(&gray, &CompileConfig::default());
        Ok(marker.to_bytes())
    }) {
        Some(bytes) => match env.byte_array_from_slice(&bytes) {
            Ok(a) => a.into_raw(),
            Err(e) => {
                throw(&mut env, &format!("allocate marker bytes: {e}"));
                std::ptr::null_mut()
            }
        },
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeMarkerSize(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    index: jint,
) -> jintArray {
    let size = match guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        Ok(e
            .marker_sizes
            .get(index.max(0) as usize)
            .copied()
            .unwrap_or((0, 0)))
    }) {
        Some(s) => s,
        None => return std::ptr::null_mut(),
    };
    let out = [size.0 as i32, size.1 as i32];
    match env.new_int_array(2) {
        Ok(arr) => {
            if let Err(e) = env.set_int_array_region(&arr, 0, &out) {
                throw(&mut env, &format!("write marker size: {e}"));
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        Err(e) => {
            throw(&mut env, &format!("allocate marker size: {e}"));
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeFocalRatio(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jdouble {
    match guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        Ok(e.session.focal_ratio())
    }) {
        Some(v) => v,
        None => 0.0,
    }
}

fn process_y_slice(
    session: &mut Session,
    y: &[u8],
    stride: usize,
    w: usize,
    h: usize,
    ow: usize,
    oh: usize,
    rotation: i32,
    timestamp_ms: f64,
) -> Result<Vec<f64>, String> {
    let gray = gray_from_y_plane_rotated(y, stride, w, h, rotation)?;
    let gray = if gray.w == ow && gray.h == oh { gray } else { gray.resize_area(ow, oh) };
    let results = session.process(&gray, timestamp_ms);
    let mut out = Vec::with_capacity(results.len() * RESULT_STRIDE);
    encode_results(&results, session.focal_ratio(), &mut out);
    Ok(out)
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeProcessYBuffer(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    y: JByteBuffer,
    stride: jint,
    len: jint,
    width: jint,
    height: jint,
    out_width: jint,
    out_height: jint,
    rotation: jint,
    timestamp_ms: jdouble,
) -> jdoubleArray {
    let (w, h) = (width.max(0) as usize, height.max(0) as usize);
    let (ow, oh) = (out_width.max(0) as usize, out_height.max(0) as usize);
    let stride = stride.max(0) as usize;
    let len = len.max(0) as usize;
    if w == 0 || h == 0 || ow == 0 || oh == 0 {
        throw(&mut env, "frame dimensions must be positive");
        return std::ptr::null_mut();
    }
    if stride < w {
        throw(&mut env, "y-plane stride is smaller than width");
        return std::ptr::null_mut();
    }
    if len < stride * (h - 1) + w {
        throw(&mut env, "direct y-plane buffer is shorter than stride*(height-1)+width");
        return std::ptr::null_mut();
    }
    let ptr = match env.get_direct_buffer_address(&y) {
        Ok(p) => p,
        Err(e) => {
            throw(&mut env, &format!("get direct y-plane address: {e}"));
            return std::ptr::null_mut();
        }
    };
    if ptr.is_null() {
        throw(&mut env, "direct y-plane buffer has no address");
        return std::ptr::null_mut();
    }
    // SAFETY: the Java ByteBuffer is a live local reference for the duration of
    // this JNI call; direct buffer memory cannot move. The caller validated that
    // the buffer covers stride*(height-1)+width.
    let data = unsafe { std::slice::from_raw_parts(ptr, len) };
    match guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        process_y_slice(&mut e.session, data, stride, w, h, ow, oh, rotation, timestamp_ms)
    }) {
        Some(out) => {
            let arr = match env.new_double_array(out.len() as i32) {
                Ok(a) => a,
                Err(e) => {
                    throw(&mut env, &format!("allocate result array: {e}"));
                    return std::ptr::null_mut();
                }
            };
            if let Err(e) = env.set_double_array_region(&arr, 0, &out) {
                throw(&mut env, &format!("write result array: {e}"));
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_dimerry_artrack_TracearNative_nativeProcessY(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    y: JByteArray,
    stride: jint,
    width: jint,
    height: jint,
    out_width: jint,
    out_height: jint,
    rotation: jint,
    timestamp_ms: jdouble,
) -> jdoubleArray {
    let (w, h) = (width.max(0) as usize, height.max(0) as usize);
    let (ow, oh) = (out_width.max(0) as usize, out_height.max(0) as usize);
    let stride = stride.max(0) as usize;
    if w == 0 || h == 0 || ow == 0 || oh == 0 {
        throw(&mut env, "frame dimensions must be positive");
        return std::ptr::null_mut();
    }
    if stride < w {
        throw(&mut env, "y-plane stride is smaller than width");
        return std::ptr::null_mut();
    }
    let data = match env.convert_byte_array(&y) {
        Ok(v) => v,
        Err(e) => {
            throw(&mut env, &format!("read y-plane: {e}"));
            return std::ptr::null_mut();
        }
    };
    match guarded(&mut env, || {
        let e = unsafe { engine_mut(handle)? };
        process_y_slice(&mut e.session, &data, stride, w, h, ow, oh, rotation, timestamp_ms)
    }) {
        Some(out) => {
            let arr = match env.new_double_array(out.len() as i32) {
                Ok(a) => a,
                Err(e) => {
                    throw(&mut env, &format!("allocate result array: {e}"));
                    return std::ptr::null_mut();
                }
            };
            if let Err(e) = env.set_double_array_region(&arr, 0, &out) {
                throw(&mut env, &format!("write result array: {e}"));
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        None => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rotation_90_is_clockwise() {
        let mut img = GrayImage::new(2, 3);
        for y in 0..3 {
            for x in 0..2 {
                img.set(x, y, (y * 2 + x) as u8);
            }
        }
        let r = rotate(img, 90);
        assert_eq!((r.w, r.h), (3, 2));
        // source top-left (0,0) lands at dest top-right (2,0)
        assert_eq!(r.at(2, 0), 0);
        assert_eq!(r.at(0, 0), 4);
    }

    #[test]
    fn y_plane_stride_crop() {
        let y = [1u8, 2, 3, 99, 4, 5, 6];
        let g = gray_from_y_plane(&y, 4, 3, 2).unwrap();
        assert_eq!(g.data, vec![1, 2, 3, 4, 5, 6]);
        assert!(gray_from_y_plane(&y[..5], 4, 3, 2).is_err());
    }
}
