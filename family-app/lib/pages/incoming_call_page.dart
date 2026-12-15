import 'dart:async';

import 'package:cloud_firestore/cloud_firestore.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../util.dart';
import 'video_call_page.dart';

/// 機器人打來的視訊（長輩跟機器人說「打給女兒」）：
/// 點推播通知打開 App 就到這頁，按「接聽」接通，按「拒接」機器人會跟長輩說晚點再打。
/// 響 45 秒沒接會自動結束（機器人那邊也會掛掉）。
class IncomingCallPage extends StatefulWidget {
  const IncomingCallPage({super.key, required this.deviceId, required this.callId, required this.elderName});
  final String deviceId;
  final String callId;
  final String elderName;
  @override
  State<IncomingCallPage> createState() => _IncomingCallPageState();
}

class _IncomingCallPageState extends State<IncomingCallPage> {
  StreamSubscription? _sub;
  Timer? _buzz;
  bool _busy = false, _closed = false;

  @override
  void initState() {
    super.initState();
    // 機器人取消、已經過了 45 秒、或在別支手機接了：關掉這頁
    _sub = FirebaseFirestore.instance.collection('devices').doc(widget.deviceId).collection('calls').doc(widget.callId).snapshots().listen((s) {
      final d = s.data();
      if (d == null) return;
      final expired = (d['expiresAt'] as num? ?? 0) < DateTime.now().millisecondsSinceEpoch;
      if (!_busy && (d['status'] != 'ringing' || expired)) _close('這通視訊已經結束了');
    });
    // 沒有鈴聲套件：用震動提醒（約每 2 秒一次）
    HapticFeedback.heavyImpact();
    _buzz = Timer.periodic(const Duration(seconds: 2), (_) => HapticFeedback.heavyImpact());
    Future.delayed(const Duration(seconds: 46), () => _close('${widget.elderName}的視訊沒有接到'));
  }

  void _close(String msg) {
    if (_closed || !mounted) return;
    _closed = true;
    _buzz?.cancel();
    toast(context, msg);
    Navigator.pop(context);
  }

  Future<void> _act(bool answer) async {
    if (_busy) return;
    setState(() => _busy = true);
    _buzz?.cancel();
    try {
      final r = await functions.httpsCallable('answerRobotCall').call({'deviceId': widget.deviceId, 'callId': widget.callId, 'action': answer ? 'answer' : 'decline'});
      if (!mounted) return;
      _closed = true;
      if (!answer) { Navigator.pop(context); return; }
      final creds = Map<String, dynamic>.from(r.data as Map);
      Navigator.pushReplacement(context, MaterialPageRoute(builder: (_) =>
          VideoCallPage(deviceId: widget.deviceId, elderName: widget.elderName, joinCreds: creds)));
    } catch (e) {
      _closed = false;
      _close('接不起來：${errText(e)}');
    }
  }

  @override
  void dispose() {
    _sub?.cancel();
    _buzz?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        backgroundColor: robotBg,
        body: SafeArea(
          child: Column(children: [
            const Spacer(),
            const Icon(Icons.videocam, color: robotEye, size: 72),
            const SizedBox(height: 20),
            Text(widget.elderName, style: const TextStyle(color: Colors.white, fontSize: 32, fontWeight: FontWeight.bold)),
            const SizedBox(height: 8),
            const Text('從照護機器人打視訊給你', style: TextStyle(color: Colors.white70, fontSize: 18)),
            const Spacer(),
            Padding(
              padding: const EdgeInsets.only(bottom: 48),
              child: Row(mainAxisAlignment: MainAxisAlignment.spaceEvenly, children: [
                _btn(Icons.call_end, alertRed, '拒接', () => _act(false)),
                _btn(Icons.videocam, okGreen, '接聽', () => _act(true)),
              ]),
            ),
          ]),
        ),
      );

  Widget _btn(IconData icon, Color bg, String label, VoidCallback onTap) => Column(mainAxisSize: MainAxisSize.min, children: [
        Material(color: bg, shape: const CircleBorder(),
            child: InkWell(customBorder: const CircleBorder(), onTap: _busy ? null : onTap,
                child: SizedBox(width: 76, height: 76, child: Icon(icon, color: Colors.white, size: 36)))),
        const SizedBox(height: 8),
        Text(label, style: const TextStyle(color: Colors.white, fontSize: 16)),
      ]);
}
