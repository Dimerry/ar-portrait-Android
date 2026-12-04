package com.dimerry.artrack;

import android.app.Application;

public class App extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        Trace.init(this);
        Trace.log("App", "onCreate");
        CrashLog.install(this);
        migrateDefaults();
    }

    /**
     * 1.1.0 起「动态照片」和「陀螺仪补偿」默认关闭。
     * 默认值只对全新安装生效；老安装里存过 true 的会被旧默认带上来，
     * 所以做一次性迁移把它们关掉，之后仍以用户自己的开关为准。
     */
    private void migrateDefaults() {
        android.content.SharedPreferences sp =
                getSharedPreferences(SettingsActivity.PREFS, MODE_PRIVATE);
        int ver = sp.getInt("defaults_v", 0);
        if (ver >= 2) return;
        if (ver < 1) {
            sp.edit()
                    .putBoolean(SettingsActivity.K_HEIF, false)
                    .putInt("defaults_v", 1)
                    .apply();
            ver = 1;
        }
        if (ver < 2) {
            // v2：陀螺仪补偿改成默认开启、补偿强度默认 40ms（用户实测扫视更跟手）
            sp.edit()
                    .putBoolean(SettingsActivity.K_PREDICT, true)
                    .putInt(SettingsActivity.K_PRED_SPAN, 40)
                    .putInt("defaults_v", 2)
                    .apply();
        }
    }
}
