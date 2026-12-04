package com.dimerry.artrack;

import android.os.SystemClock;

/**
 * 相机时间戳的基准归一化。
 *
 * <p>Camera2 的 {@code SENSOR_TIMESTAMP} 大多数机型是 {@code elapsedRealtimeNanos} 基准，
 * 少数是 {@code System.nanoTime()}（uptime）基准，且没有可靠的运行时标志可读。
 * 这里用"哪个假设更接近当前时刻"来判定，两者相差可能达到数分钟（深睡），
 * 所以判错的话会表现为位姿时间戳整段错位，卡尔曼的 dt 直接崩掉。</p>
 */
public final class CameraClock {

    private CameraClock() {
    }

    /** 把相机 sensor 时间戳（ns）换算成 elapsedRealtime 毫秒 */
    public static long toElapsedMs(long sensorNs) {
        if (sensorNs <= 0) return SystemClock.elapsedRealtime();
        long nowElapsed = SystemClock.elapsedRealtimeNanos();
        long offset = nowElapsed - System.nanoTime();   // uptime -> elapsed 的差值
        long realtime = sensorNs;
        long uptime = sensorNs + offset;
        long dRealtime = Math.abs(nowElapsed - realtime);
        long dUptime = Math.abs(nowElapsed - uptime);
        long pick = dRealtime <= dUptime ? realtime : uptime;
        return pick / 1_000_000L;
    }
}