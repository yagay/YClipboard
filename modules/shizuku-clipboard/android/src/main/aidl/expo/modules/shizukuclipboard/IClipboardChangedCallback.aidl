package expo.modules.shizukuclipboard;

import android.os.Bundle;

interface IClipboardChangedCallback {
    void onPrimaryClipChanged() = 1;
    oneway void onPrimaryClipSnapshot(in Bundle snapshot) = 2;
}
