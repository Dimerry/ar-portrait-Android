# TraceAR native core (Android)

This directory vendors [TraceAR](https://github.com/CagKebabi/TraceAR)'s portable
Rust tracking core and wraps it in a small JNI library. The web SDK's
worker/WASM layer is **not** used: the core is plain `std` Rust and compiles
directly for Android.

- Upstream: `CagKebabi/TraceAR`, commit `36e76944e72c4c60b88bbfa08dabdcc71268f636`
  (`tracear-core` 0.2.1, MIT).
- `tracear-core/` is vendored **unmodified** (including its tests and examples).
  Keep it that way when updating so upstream fixes can be diffed cleanly.
- `src/lib.rs` is ours: JNI exports used by
  `app/src/main/java/com/dimerry/artrack/TracearNative.java`.

## Layout

```text
native/
├── Cargo.toml              cdylib "libtracear.so"
├── src/lib.rs              JNI bridge (engine, compile, Y-plane process)
├── tracear-core/           vendored upstream crate (MIT, see LICENSE)
└── tests/.../TracearHostSmoke.java   desktop JNI smoke test
```

## Build

```bash
bash tools/build-tracear.sh                  # arm64-v8a + armeabi-v7a
TRACEAR_ABIS=arm64-v8a bash tools/build-tracear.sh
```

The script sources `tools/env.sh`, finds the NDK, sets the per-target linker
(`aarch64-linux-android24-clang` / `armv7a-linux-androideabi24-clang`), runs
Cargo, strips and copies to `app/src/main/jniLibs/<abi>/libtracear.so`.
aarch64 builds add `-C target-feature=+neon`; `TRACEAR_CPU=cortex-a76` is an
optional local codegen experiment (not the default, to stay compatible with all
ARMv8 devices).

`app/build.gradle` also declares a `buildTracearNative` task wired to
`preBuild`: a normal Gradle build produces the `.so` if the Rust sources or
script changed, and skips it otherwise. A host C toolchain is still needed by
Cargo for build-script linking; this machine falls back to `~/opt/gcc12/bin`.

## Test

```bash
bash tools/test-tracear-host.sh    # desktop: compile + synthetic detection + tracking
(cd native && cargo test --release)            # JNI helpers
(cd native/tracear-core && cargo test --release)  # upstream core suite (64 tests)
```

On device, Settings → **TraceAR 自检** compiles a generated texture, renders a
synthetic camera frame, calls the real `libtracear.so`, and reports status,
corner error and timing without needing a printed target.

## JNI surface

`TracearNative` is intentionally thin and mirrors TraceAR's WASM engine API:

| method | purpose |
| --- | --- |
| `nativeCreate/Destroy` | engine lifetime |
| `nativeAddMarker(bytes, physWidth)` | add one `.tracear` blob |
| `nativeAddPack(bytes, widths)` | add a multi-marker pack |
| `nativeCompileArgb(argb, w, h)` | marker compiler (`.tracear` v2) |
| `nativeMarkerSize(handle, idx)` | marker pixel dimensions |
| `nativeSetMaxTracked/MaxPerFrame` | scheduling (Android uses 1 / 4) |
| `nativeProcessY(...)` | one camera frame from a Java `byte[]` Y plane (tests/fallback) |
| `nativeProcessYBuffer(...)` | zero-copy direct `ByteBuffer` Y plane, rotates/grayscales in one pass |
| `nativeReset` | drop tracking/filter state |

`nativeProcessYBuffer` takes the direct Y plane with its row stride, a
clockwise display rotation (`0/90/180/270`), and output dimensions. Rotation
and area-resize happen in Rust, so the Java side does not need an OpenCV Mat
or a Java `byte[]` copy for the camera path. The Android app requests a
640×480 analysis stream and caps the processed long side at 640.
The returned buffer is `37` doubles per loaded marker:

```text
[status, h00..h22, nGood, nTotal, quality, poseValid,
 qx,qy,qz,qw, tx,ty,tz, vx,vy,vz, wx,wy,wz, posLag, rotLag,
 rqx,rqy,rqz,rqw, rtx,rty,rtz, focalRatio]
```

Homographies map marker level-0 px → output-frame px. `TracearScanner` parses
the pose fields into a `ScanResult`; `TracearPose` then uses the filtered 6DoF
pose + SE(3) velocity to predict the display-time pose and project the marker
plane. The old homography smoothing / gyro chain no longer exists.
