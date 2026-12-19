package expo.modules.shizukuclipboard;

import android.app.PendingIntent;

interface IRootRecoveryService {
    void watch(IBinder token, in PendingIntent recovery);
    void clear(IBinder token);
    void ready(IBinder token);
    void failed(IBinder token);
}
