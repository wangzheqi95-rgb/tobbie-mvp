import 'dart:async';

import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_core/firebase_core.dart';
import 'package:flutter/material.dart';

import 'firebase_options.dart'; // Firebase 連線設定（公開資訊，已進版控）
import 'notifications.dart';
import 'pages/shell.dart';
import 'pages/login_page.dart';
import 'util.dart';

/// Neara 家屬 App：收警報、看事件報告、管理長者資料、綁定機器人與 LINE。
Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  debugPrint('[Neara] 連線 Firebase…');
  await Firebase.initializeApp(options: DefaultFirebaseOptions.currentPlatform);
  debugPrint('[Neara] Firebase 已連線，顯示畫面');
  runApp(const NearaFamilyApp());
  // 推播設定放到背景：模擬器沒有推播、或使用者沒給權限時可能失敗或卡住，都不能擋住畫面
  unawaited(Notifications.init()
      .timeout(const Duration(seconds: 15))
      .then((_) => debugPrint('[Neara] 推播設定完成'))
      .catchError((Object e) => debugPrint('[Neara] 推播設定沒完成（不影響使用）：$e')));
}

class NearaFamilyApp extends StatelessWidget {
  const NearaFamilyApp({super.key});

  @override
  Widget build(BuildContext context) {
    final scheme = ColorScheme.fromSeed(seedColor: brandTeal, primary: brandTeal, error: alertRed);
    return MaterialApp(
      title: 'Neara 家屬',
      theme: ThemeData(colorScheme: scheme, useMaterial3: true, scaffoldBackgroundColor: brandCream,
          appBarTheme: const AppBarTheme(backgroundColor: brandCream)),
      darkTheme: ThemeData(colorScheme: ColorScheme.fromSeed(seedColor: brandTeal, brightness: Brightness.dark), useMaterial3: true),
      navigatorKey: Notifications.navigatorKey,
      home: StreamBuilder<User?>(
        stream: FirebaseAuth.instance.authStateChanges(),
        builder: (context, snap) {
          if (snap.connectionState == ConnectionState.waiting) {
            return const Scaffold(body: Center(child: CircularProgressIndicator()));
          }
          if (snap.data == null) return const LoginPage();
          Notifications.registerToken(snap.data!.uid);
          return const Shell();
        },
      ),
    );
  }
}
