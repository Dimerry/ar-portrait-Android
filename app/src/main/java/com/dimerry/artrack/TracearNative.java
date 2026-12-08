package com.dimerry.artrack;

import java.nio.ByteBuffer;

/**
 * Thin JNI binding for the vendored TraceAR Rust tracking core
 * ({@code native/}). One instance of the native engine is created per camera
 * session; calls are serialized by {@link TracearScanner}.
 *
 * <p>This class deliberately depends on nothing but the JVM so the same code
 * can be compiled on a desktop for host-side smoke tests.</p>
 */
final class TracearNative {

    /** Mirrors {@code RESULT_STRIDE} in native/src/lib.rs. */
    static final int RESULT_STRIDE = 37;

    private static final boolean LOADED;

    static {
        boolean ok = false;
        try {
            System.loadLibrary("tracear");
            ok = true;
        } catch (Throwable ignored) {
            // Unsupported ABIs / missing .so: the app reports that scanning is unavailable.
        }
        LOADED = ok;
    }

    private TracearNative() {
    }

    static boolean available() {
        return LOADED;
    }

    static native long nativeCreate();

    static native void nativeDestroy(long handle);

    static native void nativeReset(long handle);

    static native void nativeSetMaxTracked(long handle, int n);

    static native void nativeSetMaxPerFrame(long handle, int n);

    /** Freeze the focal estimate (f / long side) at {@code ratio}; <= 0 resumes self-calibration. */
    static native void nativeSetFocalRatio(long handle, double ratio);

    static native int nativeAddMarker(long handle, byte[] marker, double physicalWidth);

    static native int[] nativeAddPack(long handle, byte[] pack, double[] physicalWidths);

    /** Compile an ARGB image into a `.tracear` v2 marker blob. */
    static native byte[] nativeCompileArgb(int[] argb, int width, int height);

    /** @return {width, height} of the compiled marker at {@code index}. */
    static native int[] nativeMarkerSize(long handle, int index);

    static native double nativeFocalRatio(long handle);

    /**
     * Detect/track one camera frame from its Y (luma) plane.
     *
     * @param stride    row pitch of {@code y} in bytes (>= width)
     * @param rotation  clockwise display rotation: 0/90/180/270
     * @param timestamp frame capture time in ms (monotonic)
     * @return flat {@link #RESULT_STRIDE} doubles per marker, empty on error
     */
    static native double[] nativeProcessY(long handle, byte[] y, int stride,
                                          int width, int height,
                                          int outWidth, int outHeight,
                                          int rotation, double timestamp);

    /**
     * Zero-copy variant for CameraX direct Y buffers: no Java byte[] copy and
     * no JNI array copy. Rotation is folded into the native grayscale pass.
     */
    static native double[] nativeProcessYBuffer(long handle, ByteBuffer y,
                                                int stride, int length,
                                                int width, int height,
                                                int outWidth, int outHeight,
                                                int rotation, double timestamp);
}
