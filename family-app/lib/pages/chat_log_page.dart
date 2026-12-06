import 'package:cloud_firestore/cloud_firestore.dart';
import 'package:flutter/material.dart';
import 'package:intl/intl.dart';

import '../util.dart';

/// 對話紀錄：長輩跟機器人聊了什麼（家人在「長輩資料」打開「記錄對話」才會記；保留 90 天）。
/// 只記經過 AI 的對話，機器人固定的提醒、確認問句不記。只有家人看得到，守護中心看不到。
class ChatLogPage extends StatelessWidget {
  const ChatLogPage({super.key, required this.deviceId});
  final String deviceId;

  static const _actions = {
    'call': '要打電話', 'line': '要傳 LINE', 'reminder_add': '新增提醒', 'reminder_cancel': '取消提醒',
    'get_weather': '問天氣', 'end': '結束聊天',
  };

  @override
  Widget build(BuildContext context) {
    final ref = FirebaseFirestore.instance.collection('devices').doc(deviceId);
    return Scaffold(
      appBar: AppBar(title: const Text('對話紀錄')),
      body: StreamBuilder<DocumentSnapshot<Map<String, dynamic>>>(
        stream: ref.snapshots(),
        builder: (context, ds) {
          final on = (ds.data?.data()?['chatLog'] as Map?)?['enabled'] == true;
          return StreamBuilder<QuerySnapshot<Map<String, dynamic>>>(
            stream: ref.collection('chats').orderBy('t', descending: true).limit(200).snapshots(),
            builder: (context, s) {
              final docs = s.data?.docs ?? const [];
              final children = <Widget>[
                if (!on)
                  Container(
                    margin: const EdgeInsets.only(bottom: 12), padding: const EdgeInsets.all(14),
                    decoration: BoxDecoration(color: amberLight, borderRadius: BorderRadius.circular(14)),
                    child: const Text('目前沒有記錄對話。要記錄，請到「長輩資料」打開「記錄對話」（請先取得長輩同意）。', style: TextStyle(color: amber, height: 1.5)),
                  ),
                if (s.hasData && docs.isEmpty) const Padding(padding: EdgeInsets.all(12), child: Text('還沒有對話紀錄。')),
              ];
              String? lastDay;
              for (final d in docs) {
                final x = d.data();
                final t = DateTime.fromMillisecondsSinceEpoch((x['t'] as num).toInt());
                final day = '${DateFormat('yyyy/MM/dd').format(t)}（${'一二三四五六日'[t.weekday - 1]}）';
                if (day != lastDay) {
                  children.add(Padding(padding: const EdgeInsets.fromLTRB(4, 14, 4, 6), child: Text(day, style: const TextStyle(fontWeight: FontWeight.bold, color: brandMuted))));
                  lastDay = day;
                }
                children.add(Container(
                  margin: const EdgeInsets.only(bottom: 8), padding: const EdgeInsets.all(12),
                  decoration: cardDecoration,
                  child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                    Row(children: [
                      Text(DateFormat('HH:mm').format(t), style: const TextStyle(fontSize: 12, color: brandMuted)),
                      if (_actions[x['action']] != null) ...[
                        const SizedBox(width: 8),
                        Container(padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                            decoration: BoxDecoration(color: brandTealLight, borderRadius: BorderRadius.circular(999)),
                            child: Text(_actions[x['action']]!, style: const TextStyle(fontSize: 12, color: brandTeal))),
                      ],
                    ]),
                    const SizedBox(height: 6),
                    Text('長輩：${x['user'] ?? ''}', style: const TextStyle(fontSize: 16, height: 1.5)),
                    Text('機器人：${x['reply'] ?? ''}', style: const TextStyle(fontSize: 16, height: 1.5, color: brandTeal)),
                  ]),
                ));
              }
              return ListView(padding: const EdgeInsets.all(16), children: children);
            },
          );
        },
      ),
    );
  }
}
