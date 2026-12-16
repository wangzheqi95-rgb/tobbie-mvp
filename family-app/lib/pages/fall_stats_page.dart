import 'package:flutter/material.dart';

import '../util.dart';

/// 跌倒原因統計（這個月）：怎麼跌的、在哪裡、環境因素，和改善建議。
/// 只算機器人有拍到跌倒過程的事件（長輩說沒事的也算，因為真的跌了一跤）；測試事件不算。
class FallStatsPage extends StatefulWidget {
  const FallStatsPage({super.key, required this.deviceId});
  final String deviceId;
  @override
  State<FallStatsPage> createState() => _FallStatsPageState();
}

class _FallStatsPageState extends State<FallStatsPage> {
  Map<String, dynamic>? _s;
  String? _err;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final r = await functions.httpsCallable('getFallStats').call({'deviceId': widget.deviceId});
      setState(() { _s = Map<String, dynamic>.from(r.data as Map); _err = null; });
    } catch (e) {
      setState(() => _err = errText(e));
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = _s;
    return Scaffold(
      appBar: AppBar(title: const Text('跌倒原因統計')),
      body: _err != null
          ? Center(child: Padding(padding: const EdgeInsets.all(24), child: Text('讀取失敗：$_err')))
          : s == null
              ? const Center(child: CircularProgressIndicator())
              : RefreshIndicator(
                  onRefresh: _load,
                  child: ListView(padding: const EdgeInsets.all(16), children: [
                    Text('${s['month']}　共 ${s['total']} 次', style: Theme.of(context).textTheme.headlineSmall),
                    const SizedBox(height: 4),
                    const Text('只算機器人有拍到跌倒過程的事件；原因是推測，不一定正確。', style: TextStyle(fontSize: 12, color: Colors.black54)),
                    if ((s['total'] as num? ?? 0) == 0)
                      const Padding(padding: EdgeInsets.only(top: 32), child: Text('這個月還沒有拍到跌倒。', textAlign: TextAlign.center)),
                    if ((s['suggestions'] as List?)?.isNotEmpty == true) ...[
                      _title('改善建議'),
                      for (final x in s['suggestions'] as List)
                        Container(
                          margin: const EdgeInsets.only(bottom: 8),
                          padding: const EdgeInsets.all(12),
                          decoration: cardDecoration,
                          child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                            Text('${x['text']}', style: const TextStyle(fontSize: 16)),
                            const SizedBox(height: 4),
                            Text('因為：${x['because']}', style: const TextStyle(fontSize: 12, color: Colors.black54)),
                          ]),
                        ),
                    ],
                    _counts('怎麼跌的', s['byCategory']),
                    _counts('在哪裡', s['byRoom']),
                    _counts('環境因素', s['byHazard']),
                    if ((s['recent'] as List?)?.isNotEmpty == true) ...[
                      _title('這個月的紀錄'),
                      for (final r in s['recent'] as List)
                        ListTile(
                          contentPadding: EdgeInsets.zero,
                          title: Text('${r['summary']}'),
                          subtitle: Text('${fmtTime(r['start'])}｜把握程度：${r['confidence']}'),
                        ),
                    ],
                  ]),
                ),
    );
  }

  Widget _title(String t) => Padding(padding: const EdgeInsets.only(top: 20, bottom: 8), child: Text(t, style: Theme.of(context).textTheme.titleMedium));

  Widget _counts(String title, dynamic list) {
    final l = (list as List?) ?? const [];
    if (l.isEmpty) return const SizedBox.shrink();
    final max = l.map((x) => (x['count'] as num).toInt()).reduce((a, b) => a > b ? a : b);
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      _title(title),
      for (final x in l)
        Padding(
          padding: const EdgeInsets.symmetric(vertical: 4),
          child: Row(children: [
            SizedBox(width: 150, child: Text('${x['label']}')),
            Expanded(child: LinearProgressIndicator(value: (x['count'] as num) / max, minHeight: 10, color: brandTeal, backgroundColor: brandTealLight)),
            SizedBox(width: 40, child: Text(' ${x['count']} 次')),
          ]),
        ),
    ]);
  }
}
