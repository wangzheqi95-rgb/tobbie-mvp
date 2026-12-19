import 'dart:async';

import 'package:cloud_firestore/cloud_firestore.dart';
import 'package:firebase_messaging/firebase_messaging.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter_local_notifications/flutter_local_notifications.dart';
import 'package:apns_probe/apns_probe.dart';

import 'pages/incident_page.dart';
import 'pages/incoming_call_page.dart';

/// 推播：
///  - 兩個 Android 通知頻道：neara_critical（緊急，最高優先、響鈴）與 neara_info（一般）。
///  - 前景收到時也跳出通知；點通知直接打開事件報告。
///  - 推播 token 存到 users/{uid}.fcmTokens，後端據此發送。
///  - iOS 緊急通知（Critical Alert，勿擾模式也會響）需另外向 Apple 申請權限。
class Notifications {
  static final navigatorKey = GlobalKey<NavigatorState>();
  static final _local = FlutterLocalNotificationsPlugin();
  static const _critical = AndroidNotificationChannel('neara_critical', '緊急警報',
      description: '長者可能跌倒且沒有回應', importance: Importance.max, playSound: true, enableVibration: true);
  static const _info = AndroidNotificationChannel('neara_info', '一般通知', description: '機器人確認中、已取消、已結案', importance: Importance.defaultImportance);
  static const _call = AndroidNotificationChannel('neara_call', '視訊來電', description: '長輩從機器人打視訊給你', importance: Importance.max, playSound: true, enableVibration: true);

  static Future<void> init() async {
    await _local.initialize(
      const InitializationSettings(android: AndroidInitializationSettings('@mipmap/ic_launcher'), iOS: DarwinInitializationSettings(requestAlertPermission: false, requestBadgePermission: false, requestSoundPermission: false)),
      onDidReceiveNotificationResponse: (r) => _open(r.payload),
    );
    final android = _local.resolvePlatformSpecificImplementation<AndroidFlutterLocalNotificationsPlugin>();
    await android?.createNotificationChannel(_critical);
    await android?.createNotificationChannel(_info);
    await android?.createNotificationChannel(_call);

    FirebaseMessaging.onMessage.listen((m) {
      // 機器人打來的視訊：App 開著就直接跳出接聽畫面
      if (m.data['type'] == 'call') { _open(_payloadOf(m.data)); return; }
      final n = m.notification;
      if (n == null) return;
      final critical = m.data['level'] == 'critical';
      final ch = critical ? _critical : _info;
      _local.show(m.hashCode, n.title, n.body,
          NotificationDetails(
            android: AndroidNotificationDetails(ch.id, ch.name,
                importance: ch.importance, priority: critical ? Priority.max : Priority.defaultPriority, fullScreenIntent: critical),
            iOS: const DarwinNotificationDetails(presentSound: true),
          ),
          payload: _payloadOf(m.data));
    });
    FirebaseMessaging.onMessageOpenedApp.listen((m) => _open(_payloadOf(m.data)));
    final initial = await FirebaseMessaging.instance.getInitialMessage();
    if (initial != null) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _open(_payloadOf(initial.data)));
    }
  }

  /// 要求通知權限（新手引導第一步按「同意並繼續」時呼叫；已同意過不會再問）。
  static Future<void> requestPermission() async {
    try {
      await FirebaseMessaging.instance.requestPermission(alert: true, sound: true, badge: true, criticalAlert: true);
      final android = _local.resolvePlatformSpecificImplementation<AndroidFlutterLocalNotificationsPlugin>();
      await android?.requestNotificationsPermission(); // Android 13 以上
    } catch (_) {}
  }

  /// 這支手機收不收得到推播（「我的」頁面顯示）。
  static final status = ValueNotifier<String>('檢查中…');
  static StreamSubscription<String>? _refresh;

  /// 把這支手機的推播代碼存到 users/{uid}.fcmTokens（後端靠它送通知、機器人打視訊）。
  /// iPhone 要先拿到 Apple 的推播編號（APNs）才拿得到推播代碼：太早拿會失敗，所以最多等 10 秒。
  static Future<void> registerToken(String uid) async {
    try {
      final s = await FirebaseMessaging.instance.getNotificationSettings();
      if (s.authorizationStatus == AuthorizationStatus.denied) {
        status.value = '收不到：通知被關掉了（到手機「設定 → 通知 → Neara 家屬」打開）';
        return;
      }
      if (defaultTargetPlatform == TargetPlatform.iOS) {
        await ApnsProbe.register(); // Firebase 套件在新的 iOS 啟動方式下不會自己註冊，由 App 主動要推播編號
        String? apns;
        for (var i = 0; i < 10 && apns == null; i++) {
          apns = await FirebaseMessaging.instance.getAPNSToken();
          if (apns == null) await Future.delayed(const Duration(seconds: 1));
        }
        if (apns == null) { status.value = await _apnsReason(); return; }
      }
      final t = await FirebaseMessaging.instance.getToken();
      if (t == null) { status.value = '收不到：拿不到推播代碼'; return; }
      await _save(uid, t);
      status.value = '可以接收';
      _refresh ??= FirebaseMessaging.instance.onTokenRefresh.listen((nt) => _save(uid, nt)); // 代碼更新時自動存
    } catch (e) {
      status.value = '收不到：$e';
    }
  }

  /// 拿不到 Apple 推播編號時，看 Apple 實際回了什麼，換成看得懂的原因。
  static Future<String> _apnsReason() async {
    final p = await ApnsProbe.status();
    if (p == null) return '收不到：拿不到 Apple 推播編號（APNs），也讀不到 Apple 的回覆（請重新建置安裝 App）';
    switch (p.callback) {
      case 'fail':
        return '收不到：Apple 拒絕註冊推播。Apple 回覆：${p.error ?? '（沒有說明）'}';
      case 'ok':
        return '收不到：Apple 有給推播編號，但沒有交給 Firebase（轉交設定問題）';
      default:
        return p.registered
            ? '收不到：iOS 顯示已註冊推播，但這次開 App 沒收到 Apple 的編號（轉交設定問題）'
            : '收不到：Apple 沒有回應（成功和失敗都沒回，App 可能根本沒向 Apple 註冊推播）';
    }
  }

  static Future<void> _save(String uid, String t) => FirebaseFirestore.instance.collection('users').doc(uid).set({
        'fcmTokens': FieldValue.arrayUnion([t]),
      }, SetOptions(merge: true));

  /// 通知帶的資料 → 點下去要打開哪一頁：「call|機器人|電話|長輩名字」或「機器人|事件」。
  static String _payloadOf(Map<String, dynamic> d) => d['type'] == 'call'
      ? 'call|${d['deviceId']}|${d['callId']}|${d['elderName'] ?? '長輩'}'
      : '${d['deviceId']}|${d['incidentId']}';

  static void _open(String? payload) {
    if (payload == null || !payload.contains('|')) return;
    final parts = payload.split('|');
    if (parts[0] == 'call' && parts.length >= 4) {
      navigatorKey.currentState?.push(MaterialPageRoute(builder: (_) => IncomingCallPage(deviceId: parts[1], callId: parts[2], elderName: parts[3])));
      return;
    }
    if (parts[0] == 'null' || parts[1] == 'null') return;
    navigatorKey.currentState?.push(MaterialPageRoute(builder: (_) => IncidentPage(deviceId: parts[0], incidentId: parts[1])));
  }
}
