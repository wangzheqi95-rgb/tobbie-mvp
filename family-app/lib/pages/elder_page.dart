import 'package:cloud_firestore/cloud_firestore.dart';
import 'package:flutter/material.dart';

import '../util.dart';

/// 長輩資料（照設計稿）：稱呼、年齡、居住狀況、慣用藥物、過敏、病史。
/// 會印在事件報告上給救護人員與醫師參考；儲存後機器人一分鐘內同步。
class ElderPage extends StatefulWidget {
  const ElderPage({super.key, required this.deviceId});
  final String deviceId;
  @override
  State<ElderPage> createState() => _ElderPageState();
}

class _ElderPageState extends State<ElderPage> {
  final _name = TextEditingController();
  final _age = TextEditingController();
  final _living = TextEditingController();
  final _meds = TextEditingController();
  final _allergies = TextEditingController();
  final _history = TextEditingController();
  bool _loaded = false, _busy = false;
  bool _face = false; // 人臉辨識同意（立刻生效，不用按儲存）
  bool _chatLog = false; // 對話紀錄同意（立刻生效，不用按儲存）
  final _robotName = TextEditingController();
  final _aiNotes = TextEditingController(); // 跟長輩聊天要注意的事（加進 AI 規則，只影響這位長輩）
  String _city = '臺北市';
  static const cities = ['臺北市', '新北市', '基隆市', '桃園市', '新竹市', '新竹縣', '苗栗縣', '臺中市', '彰化縣', '南投縣', '雲林縣',
    '嘉義市', '嘉義縣', '臺南市', '高雄市', '屏東縣', '宜蘭縣', '花蓮縣', '臺東縣', '澎湖縣', '金門縣', '連江縣'];

  @override
  void initState() {
    super.initState();
    FirebaseFirestore.instance.collection('devices').doc(widget.deviceId).get().then((s) {
      final d = s.data() ?? {};
      final e = Map<String, dynamic>.from(d['elder'] ?? {});
      _name.text = d['elderName'] ?? '';
      _face = (d['faceRecognition'] as Map?)?['enabled'] == true;
      _chatLog = (d['chatLog'] as Map?)?['enabled'] == true;
      _robotName.text = d['robotName'] ?? '小安';
      _aiNotes.text = d['aiNotes'] ?? '';
      _city = cities.contains(d['city']) ? d['city'] : '臺北市';
      _age.text = e['age'] ?? '';
      _living.text = e['living'] ?? '';
      _meds.text = e['meds'] ?? '';
      _allergies.text = e['allergies'] ?? '';
      // 舊資料只有一段文字時，先放進「病史與注意事項」，不會遺失
      _history.text = e['history'] ?? (e.isEmpty ? (d['profile'] ?? '') : '');
      if (mounted) setState(() => _loaded = true);
    });
  }

  Future<void> _save() async {
    setState(() => _busy = true);
    try {
      await functions.httpsCallable('updateDeviceConfig').call({
        'deviceId': widget.deviceId,
        'elderName': _name.text.trim(),
        'elder': {'age': _age.text, 'living': _living.text, 'meds': _meds.text, 'allergies': _allergies.text, 'history': _history.text},
        'city': _city,
        'aiNotes': _aiNotes.text.trim(),
        if (_robotName.text.trim().isNotEmpty) 'robotName': _robotName.text.trim(),
      });
      if (mounted) { toast(context, '已儲存，機器人一分鐘內會同步'); Navigator.pop(context); }
    } catch (e) {
      if (mounted) toast(context, '儲存失敗：${errText(e)}');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 打開前先說清楚會做什麼、存什麼（個資法：臉部特徵屬敏感資料，要明確同意）。
  Future<void> _toggleFace(bool on) async {
    if (on) {
      final ok = await showDialog<bool>(context: context, builder: (c) => AlertDialog(
        title: const Text('開啟人臉辨識？'),
        content: const Text('開啟後，可以在機器人的設定裡登記長輩和家人的臉，機器人就能叫出名字打招呼，也分得出家人和陌生人。\n\n'
            '・只存「臉型比例」的數字，不存照片\n・資料只放在機器人手機裡，不會上傳\n・登記前請先取得被登記的人（包括長輩）同意\n'
            '・隨時可以在這裡關掉，關掉後機器人上的臉部資料會全部刪除', style: TextStyle(height: 1.6)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('先不要')),
          FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('同意並開啟')),
        ],
      ));
      if (ok != true) return;
    }
    setState(() => _busy = true);
    try {
      await functions.httpsCallable('updateDeviceConfig').call({'deviceId': widget.deviceId, 'faceRecognition': on});
      if (mounted) { setState(() => _face = on); toast(context, on ? '已開啟，請到機器人「設定 → 登記人臉」' : '已關閉，機器人一分鐘內會刪除臉部資料'); }
    } catch (e) {
      if (mounted) toast(context, '設定失敗：${errText(e)}');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 對話紀錄：聊天內容屬於敏感個資，打開前說清楚記什麼、誰看得到、存多久。
  Future<void> _toggleChatLog(bool on) async {
    if (on) {
      final ok = await showDialog<bool>(context: context, builder: (c) => AlertDialog(
        title: const Text('開啟對話紀錄？'),
        content: const Text('開啟後，長輩跟機器人聊天的內容（長輩說的話、機器人的回答）會記下來：\n\n'
            '・家人可以在「對話紀錄」查看，守護中心看不到\n・Neara 團隊會用來改進機器人的回答\n'
            '・保留 90 天後自動刪除\n・不錄音，只記文字\n・開啟前請先取得長輩同意；隨時可以在這裡關掉', style: TextStyle(height: 1.6)),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('先不要')),
          FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('長輩同意，開啟')),
        ],
      ));
      if (ok != true) return;
    }
    setState(() => _busy = true);
    try {
      await functions.httpsCallable('updateDeviceConfig').call({'deviceId': widget.deviceId, 'chatLog': on});
      if (mounted) { setState(() => _chatLog = on); toast(context, on ? '已開啟對話紀錄' : '已關閉，之後的對話不會再記'); }
    } catch (e) {
      if (mounted) toast(context, '設定失敗：${errText(e)}');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Widget _field(String label, TextEditingController c, {int lines = 1, TextInputType? type, String? hint}) => Padding(
      padding: const EdgeInsets.only(bottom: 14),
      child: TextField(controller: c, minLines: lines, maxLines: lines == 1 ? 1 : lines + 2, keyboardType: type,
          style: const TextStyle(fontSize: 17),
          decoration: InputDecoration(labelText: label, hintText: hint, filled: true, fillColor: brandCream,
              border: const OutlineInputBorder(borderRadius: BorderRadius.all(Radius.circular(12))))));

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('長輩資料'), actions: [
        Padding(padding: const EdgeInsets.only(right: 12),
            child: FilledButton(onPressed: _busy || !_loaded ? null : _save, child: const Text('儲存'))),
      ]),
      body: !_loaded ? const Center(child: CircularProgressIndicator()) : ListView(padding: const EdgeInsets.all(16), children: [
        const Text('這些資料會印在事件報告上，給救護人員與醫師參考。儲存後機器人一分鐘內同步。',
            style: TextStyle(color: brandMuted, height: 1.6)),
        const SizedBox(height: 14),
        Container(padding: const EdgeInsets.all(16), decoration: cardDecoration, child: Column(children: [
          _field('機器人怎麼稱呼長輩', _name, hint: '例如：阿嬤'),
          _field('機器人的名字（長輩叫它才回應，2–4 個中文字）', _robotName, hint: '例如：小安'),
          Padding(
            padding: const EdgeInsets.only(bottom: 14),
            child: DropdownButtonFormField<String>(
              value: _city,
              items: [for (final c in cities) DropdownMenuItem(value: c, child: Text(c))],
              onChanged: (v) => setState(() => _city = v ?? _city),
              decoration: const InputDecoration(labelText: '所在縣市（機器人回答天氣用）', filled: true, fillColor: brandCream,
                  border: OutlineInputBorder(borderRadius: BorderRadius.all(Radius.circular(12)))),
            ),
          ),
          Row(children: [
            Expanded(child: _field('年齡', _age, type: TextInputType.number)),
            const SizedBox(width: 10),
            Expanded(child: _field('居住狀況', _living, hint: '例如：獨居')),
          ]),
        ])),
        const SizedBox(height: 14),
        Container(padding: const EdgeInsets.all(16), decoration: cardDecoration, child: Column(children: [
          _field('慣用藥物', _meds, lines: 2),
          _field('過敏', _allergies),
          _field('病史與注意事項', _history, lines: 2, hint: '例如：曾中風、使用助行器'),
        ])),
        const SizedBox(height: 14),
        Container(padding: const EdgeInsets.all(16), decoration: cardDecoration, child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          _field('跟長輩聊天要注意的事（最多 300 字）', _aiNotes, lines: 3, hint: '例如：阿嬤聽台語比較習慣，用詞簡單；不要提到爺爺過世的事'),
          const Text('機器人聊天時會照這裡說的注意，存檔後下一次聊天就生效。', style: TextStyle(color: brandMuted, fontSize: 13)),
        ])),
        const SizedBox(height: 14),
        Container(padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 4), decoration: cardDecoration, child: SwitchListTile(
          value: _face,
          onChanged: _busy ? null : _toggleFace,
          title: const Text('人臉辨識', style: TextStyle(fontWeight: FontWeight.w600)),
          subtitle: const Text('讓機器人認得長輩和家人（只在機器人上比對，不存照片）', style: TextStyle(color: brandMuted)),
        )),
        const SizedBox(height: 14),
        Container(padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 4), decoration: cardDecoration, child: SwitchListTile(
          value: _chatLog,
          onChanged: _busy ? null : _toggleChatLog,
          title: const Text('記錄對話', style: TextStyle(fontWeight: FontWeight.w600)),
          subtitle: const Text('記下長輩跟機器人聊了什麼（只有家人看得到，保留 90 天）', style: TextStyle(color: brandMuted)),
        )),
      ]),
    );
  }
}
