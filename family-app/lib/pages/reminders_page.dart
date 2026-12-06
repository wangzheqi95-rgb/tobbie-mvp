import 'package:cloud_firestore/cloud_firestore.dart';
import 'package:flutter/material.dart';

import '../util.dart';

/// 提醒（吃藥、看醫生…）：家人在這裡新增、刪除；長輩對機器人說的也會出現在這裡。
/// 雲端只有一份，機器人一分鐘內同步，到時間由機器人開口提醒。
class RemindersPage extends StatelessWidget {
  const RemindersPage({super.key, required this.deviceId});
  final String deviceId;

  static String two(int n) => n.toString().padLeft(2, '0');
  static String describe(Map r) {
    final t = '${two((r['hour'] as num).toInt())}:${two((r['minute'] as num).toInt())}';
    return r['repeat'] == 'once' ? '${r['date']} $t（只有一次）' : '每天 $t';
  }

  Future<void> _remove(BuildContext context, Map r) async {
    final ok = await showDialog<bool>(context: context, builder: (c) => AlertDialog(
      title: const Text('刪除這個提醒？'),
      content: Text('${describe(r)}　${r['text']}'),
      actions: [
        TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('取消')),
        FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('刪除')),
      ],
    ));
    if (ok != true || !context.mounted) return;
    try {
      await functions.httpsCallable('updateReminders').call({'deviceId': deviceId, 'remove': r['id']});
      if (context.mounted) toast(context, '已刪除，機器人一分鐘內同步');
    } catch (e) {
      if (context.mounted) toast(context, '刪除失敗：${errText(e)}');
    }
  }

  @override
  Widget build(BuildContext context) {
    final ref = FirebaseFirestore.instance.collection('devices').doc(deviceId);
    return Scaffold(
      appBar: AppBar(title: const Text('提醒')),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => showDialog(context: context, builder: (_) => _AddReminderDialog(deviceId: deviceId)),
        icon: const Icon(Icons.add), label: const Text('新增提醒')),
      body: StreamBuilder<DocumentSnapshot<Map<String, dynamic>>>(
        stream: ref.snapshots(),
        builder: (context, s) {
          if (!s.hasData) return const Center(child: CircularProgressIndicator());
          final list = List<Map>.from((s.data!.data()?['reminders'] as List?) ?? const [])
            ..sort((a, b) => ((a['hour'] as num) * 60 + (a['minute'] as num)).compareTo((b['hour'] as num) * 60 + (b['minute'] as num)));
          return ListView(padding: const EdgeInsets.fromLTRB(16, 16, 16, 96), children: [
            const Text('到時間機器人會開口提醒長輩。長輩也可以直接說「小安，每天早上八點提醒我吃藥」「吃藥的提醒不用了」。',
                style: TextStyle(color: brandMuted, height: 1.6)),
            const SizedBox(height: 14),
            if (list.isEmpty)
              Container(padding: const EdgeInsets.all(20), decoration: cardDecoration,
                  child: const Text('還沒有提醒。', style: TextStyle(fontSize: 16))),
            for (final r in list)
              Container(
                margin: const EdgeInsets.only(bottom: 10),
                decoration: cardDecoration,
                child: ListTile(
                  leading: const Icon(Icons.alarm, color: brandTeal),
                  title: Text('${r['text']}', style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w600)),
                  subtitle: Text(describe(r)),
                  trailing: IconButton(icon: const Icon(Icons.delete_outline), tooltip: '刪除', onPressed: () => _remove(context, r)),
                ),
              ),
          ]);
        },
      ),
    );
  }
}

class _AddReminderDialog extends StatefulWidget {
  const _AddReminderDialog({required this.deviceId});
  final String deviceId;
  @override
  State<_AddReminderDialog> createState() => _AddReminderDialogState();
}

class _AddReminderDialogState extends State<_AddReminderDialog> {
  final _text = TextEditingController();
  TimeOfDay _time = const TimeOfDay(hour: 8, minute: 0);
  bool _daily = true;
  DateTime _date = DateTime.now().add(const Duration(days: 1));
  bool _busy = false;

  String get _dateText => '${_date.year}-${RemindersPage.two(_date.month)}-${RemindersPage.two(_date.day)}';

  Future<void> _save() async {
    final t = _text.text.trim();
    if (t.isEmpty) { toast(context, '請填要提醒什麼'); return; }
    setState(() => _busy = true);
    try {
      await functions.httpsCallable('updateReminders').call({
        'deviceId': widget.deviceId,
        'add': {'text': t, 'hour': _time.hour, 'minute': _time.minute, 'repeat': _daily ? 'daily' : 'once', if (!_daily) 'date': _dateText},
      });
      if (mounted) { toast(context, '已新增，機器人一分鐘內同步'); Navigator.pop(context); }
    } catch (e) {
      if (mounted) toast(context, '新增失敗：${errText(e)}');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('新增提醒'),
      content: SingleChildScrollView(child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
        TextField(controller: _text, maxLength: 30, decoration: const InputDecoration(labelText: '要提醒什麼', hintText: '例如：吃藥、量血壓、看醫生')),
        const SizedBox(height: 8),
        SegmentedButton<bool>(
          segments: const [ButtonSegment(value: true, label: Text('每天')), ButtonSegment(value: false, label: Text('只有一次'))],
          selected: {_daily},
          onSelectionChanged: (v) => setState(() => _daily = v.first),
        ),
        const SizedBox(height: 8),
        if (!_daily)
          ListTile(contentPadding: EdgeInsets.zero, leading: const Icon(Icons.event), title: Text(_dateText),
              onTap: () async {
                final d = await showDatePicker(context: context, initialDate: _date, firstDate: DateTime.now(), lastDate: DateTime.now().add(const Duration(days: 365)));
                if (d != null) setState(() => _date = d);
              }),
        ListTile(contentPadding: EdgeInsets.zero, leading: const Icon(Icons.schedule),
            title: Text('${RemindersPage.two(_time.hour)}:${RemindersPage.two(_time.minute)}'),
            onTap: () async {
              final t = await showTimePicker(context: context, initialTime: _time);
              if (t != null) setState(() => _time = t);
            }),
      ])),
      actions: [
        TextButton(onPressed: _busy ? null : () => Navigator.pop(context), child: const Text('取消')),
        FilledButton(onPressed: _busy ? null : _save, child: const Text('新增')),
      ],
    );
  }
}
