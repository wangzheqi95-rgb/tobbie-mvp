import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

/// iPhone 向 Apple 要推播編號（APNs device token）的結果。
/// callback：'ok'＝Apple 給了編號；'fail'＝Apple 拒絕（error 是 Apple 回的原因）；'none'＝Apple 都沒有回應。
/// registered：iOS 自己記錄的「這個 App 是否已註冊推播」。
class ApnsProbe {
  static const _ch = MethodChannel('neara/apns_probe');

  /// 主動向 Apple 註冊推播（要推播編號）。允許通知之後呼叫。
  static Future<void> register() async {
    if (defaultTargetPlatform != TargetPlatform.iOS) return;
    try { await _ch.invokeMethod('register'); } catch (_) {}
  }

  static Future<({String callback, String? error, bool registered})?> status() async {
    if (defaultTargetPlatform != TargetPlatform.iOS) return null;
    try {
      final m = await _ch.invokeMapMethod<String, dynamic>('status');
      if (m == null) return null;
      return (callback: (m['callback'] as String?) ?? 'none', error: m['error'] as String?, registered: m['registered'] == true);
    } catch (_) {
      return null; // 外掛沒裝好（例如還沒重新建置）：當作查不到
    }
  }
}
