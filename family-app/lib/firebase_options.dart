// Neara 家屬 App 的 Firebase 連線設定（專案 neara-care）。
// 這些值是公開資訊（會被打包進 App 裡，任何人都拆得出來），安全靠登入與 firestore.rules 權限規則。
// 對應 Firebase 主控台 → 專案設定 → 一般 →「Neara 家屬 Android」「Neara 家屬 iOS」，套件名稱都是 tw.neara.family。
import 'package:firebase_core/firebase_core.dart' show FirebaseOptions;
import 'package:flutter/foundation.dart' show defaultTargetPlatform, kIsWeb, TargetPlatform;

class DefaultFirebaseOptions {
  static FirebaseOptions get currentPlatform {
    if (kIsWeb) throw UnsupportedError('家屬 App 沒有網頁版');
    switch (defaultTargetPlatform) {
      case TargetPlatform.android:
        return android;
      case TargetPlatform.iOS:
        return ios;
      default:
        throw UnsupportedError('家屬 App 只支援 Android 與 iOS');
    }
  }

  static const FirebaseOptions android = FirebaseOptions(
    apiKey: 'AIzaSyA25m5MpZybfX6xyL8kgOYrc7k-3agBDzA',
    appId: '1:131364085181:android:4c8717d521cb2bf14506d4',
    messagingSenderId: '131364085181',
    projectId: 'neara-care',
  );

  static const FirebaseOptions ios = FirebaseOptions(
    apiKey: 'AIzaSyA-GF4ODdeRxTwEBuMFRjthSdiVfr1tujQ',
    appId: '1:131364085181:ios:d4649bbe2bb5ca4e4506d4',
    messagingSenderId: '131364085181',
    projectId: 'neara-care',
    iosBundleId: 'tw.neara.family',
  );
}
