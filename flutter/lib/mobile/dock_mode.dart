import 'package:get/get.dart';

import '../common.dart';

/// Desktop ("dock") mode on Android: the app runs on an external monitor
/// with a physical keyboard and mouse, and the phone screen becomes a
/// touchpad (see DockController.kt / DockPadActivity.kt).
class DockMode {
  /// True while the app's window is on an external display.
  static final docked = false.obs;

  /// While docked, the mobile session toolbar is hidden unless the user
  /// asks for it from the phone's touchpad screen.
  static final toolbarVisible = false.obs;

  static bool? _lastRemoteCursorPainted;

  /// Tell the native side whether the remote page draws the remote cursor
  /// itself, so the native desk cursor can hide and not show twice.
  static void setRemoteCursorPainted(bool painted) {
    if (!isAndroid) return;
    if (_lastRemoteCursorPainted == painted) return;
    _lastRemoteCursorPainted = painted;
    gFFI.invokeMethod('dock_remote_cursor', painted);
  }

  /// Handle a call from the native side. Returns true if it was ours.
  static bool handleNativeCall(String method, dynamic arguments) {
    switch (method) {
      case 'on_dock_changed':
        docked.value = arguments is Map && arguments['docked'] == true;
        if (!docked.value) toolbarVisible.value = false;
        return true;
      case 'on_dock_toggle_toolbar':
        toolbarVisible.value = !toolbarVisible.value;
        return true;
    }
    return false;
  }
}
