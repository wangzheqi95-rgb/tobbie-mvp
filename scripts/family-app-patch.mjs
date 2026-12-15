// 家屬 App：`flutter create` 補上 android/ios 外殼之後，套用 Neara 需要的設定（可重複執行，不會重複加）。
//   - App ID：tw.neara.family（Android applicationId、iOS Bundle ID）
//   - App 名稱：Neara 家屬
//   - 權限：相機、麥克風（視訊）、通知、網路；撥電話用的 tel: 連結
//   - Android：最低版本 23（Firebase 登入需要）、Java 新語法支援（本機通知套件需要）
//   - iOS：最低版本 15（Firebase 需要）
//   - iPhone 實機（第二個參數給 Apple 開發者 Team ID 時）：簽署團隊、推播權限（aps-environment）、背景收推播
// 用法：node scripts/family-app-patch.mjs <family-app 資料夾> [Team ID]
import fs from "node:fs";
import path from "node:path";

const root = path.resolve(process.argv[2] || "family-app");
const TEAM = (process.argv[3] || "").trim();
const APP_ID = "tw.neara.family";
const NAME = "Neara 家屬";
const changed = [];

function edit(rel, fn) {
  const p = path.join(root, rel);
  if (!fs.existsSync(p)) return false;
  const before = fs.readFileSync(p, "utf8");
  const after = fn(before);
  if (after !== before) { fs.writeFileSync(p, after); changed.push(rel); }
  return true;
}
const must = (ok, msg) => { if (!ok) { console.error("✘ " + msg); process.exit(1); } };

// ---------------------------------------------------------------- Android
const kts = fs.existsSync(path.join(root, "android/app/build.gradle.kts"));
const gradle = kts ? "android/app/build.gradle.kts" : "android/app/build.gradle";
must(edit(gradle, (s) => {
  if (kts) {
    s = s.replace(/applicationId\s*=\s*"[^"]*"/, `applicationId = "${APP_ID}"`);
    s = s.replace(/minSdk\s*=\s*flutter\.minSdkVersion/, "minSdk = 23");
    if (!s.includes("isCoreLibraryDesugaringEnabled")) s = s.replace(/compileOptions\s*\{/, "compileOptions {\n        isCoreLibraryDesugaringEnabled = true");
    if (!s.includes("desugar_jdk_libs")) s += '\ndependencies {\n    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")\n}\n';
  } else {
    s = s.replace(/applicationId\s*=?\s*"[^"]*"/, `applicationId "${APP_ID}"`);
    s = s.replace(/minSdk(Version)?\s*=?\s*flutter\.minSdkVersion/, "minSdkVersion 23");
    if (!s.includes("coreLibraryDesugaringEnabled")) s = s.replace(/compileOptions\s*\{/, "compileOptions {\n        coreLibraryDesugaringEnabled true");
    if (!s.includes("desugar_jdk_libs")) s += "\ndependencies {\n    coreLibraryDesugaring 'com.android.tools:desugar_jdk_libs:2.1.4'\n}\n";
  }
  return s;
}), `找不到 ${gradle}（flutter create 有成功嗎？）`);

must(edit("android/app/src/main/AndroidManifest.xml", (s) => {
  const perms = ["INTERNET", "CAMERA", "RECORD_AUDIO", "MODIFY_AUDIO_SETTINGS", "POST_NOTIFICATIONS"]
    .filter((p) => !s.includes(`android.permission.${p}"`))
    .map((p) => `    <uses-permission android:name="android.permission.${p}"/>\n`).join("");
  if (perms) s = s.replace(/(<manifest[^>]*>\s*\n)/, `$1${perms}`);
  s = s.replace(/android:label="[^"]*"/, `android:label="${NAME}"`);
  if (!s.includes('android:scheme="tel"')) {
    s = s.replace(/<\/manifest>\s*$/, `    <!-- 一鍵撥 119／撥給家人、開條款網頁 -->
    <queries>
        <intent><action android:name="android.intent.action.DIAL"/><data android:scheme="tel"/></intent>
        <intent><action android:name="android.intent.action.VIEW"/><data android:scheme="tel"/></intent>
        <intent><action android:name="android.intent.action.VIEW"/><data android:scheme="https"/></intent>
    </queries>
</manifest>
`);
  }
  return s;
}), "找不到 AndroidManifest.xml");

// ---------------------------------------------------------------- iOS
must(edit("ios/Runner.xcodeproj/project.pbxproj", (s) => s
  .replace(/PRODUCT_BUNDLE_IDENTIFIER = [A-Za-z0-9_.\-]+?(\.RunnerTests)?;/g, (_, t) => `PRODUCT_BUNDLE_IDENTIFIER = ${APP_ID}${t || ""};`)
  .replace(/IPHONEOS_DEPLOYMENT_TARGET = [0-9.]+;/g, "IPHONEOS_DEPLOYMENT_TARGET = 15.0;")), "找不到 iOS 專案檔");

must(edit("ios/Runner/Info.plist", (s) => {
  s = s.replace(/(<key>CFBundleDisplayName<\/key>\s*<string>)[^<]*(<\/string>)/, `$1${NAME}$2`);
  const add = [
    ["NSCameraUsageDescription", "視訊通話時讓長輩看到你"],
    ["NSMicrophoneUsageDescription", "視訊通話時讓長輩聽到你的聲音"],
  ].filter(([k]) => !s.includes(`<key>${k}</key>`)).map(([k, v]) => `\t<key>${k}</key>\n\t<string>${v}</string>\n`).join("");
  if (add) s = s.replace(/<\/dict>\s*<\/plist>\s*$/, `${add}</dict>\n</plist>\n`);
  return s;
}), "找不到 Info.plist");

// iPhone 實機：簽署團隊＋推播。Team ID 不是密碼（Apple 開發者網站「會員資格」頁看得到的 10 碼英數字）
if (TEAM) {
  must(/^[A-Z0-9]{10}$/.test(TEAM), `Team ID 格式不對（應該是 10 碼大寫英文和數字）：${TEAM}`);
  const ent = path.join(root, "ios/Runner/Runner.entitlements");
  const entBody = `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>aps-environment</key>
	<string>development</string>
</dict>
</plist>
`;
  if (!fs.existsSync(ent) || fs.readFileSync(ent, "utf8") !== entBody) { fs.writeFileSync(ent, entBody); changed.push("ios/Runner/Runner.entitlements"); }
  must(edit("ios/Runner.xcodeproj/project.pbxproj", (s) => s
    .replace(/^\s*(DEVELOPMENT_TEAM|CODE_SIGN_ENTITLEMENTS|CODE_SIGN_STYLE) = [^;]*;\n/gm, "")
    .replace(/^(\s*)PRODUCT_BUNDLE_IDENTIFIER = tw\.neara\.family;\n/gm, (line, sp) =>
      `${line}${sp}DEVELOPMENT_TEAM = ${TEAM};\n${sp}CODE_SIGN_STYLE = Automatic;\n${sp}CODE_SIGN_ENTITLEMENTS = Runner/Runner.entitlements;\n`)), "找不到 iOS 專案檔");
  must(edit("ios/Runner/Info.plist", (s) => s.includes("<key>UIBackgroundModes</key>") ? s
    : s.replace(/<\/dict>\s*<\/plist>\s*$/, "\t<key>UIBackgroundModes</key>\n\t<array>\n\t\t<string>remote-notification</string>\n\t</array>\n</dict>\n</plist>\n")), "找不到 Info.plist");
}

// Podfile 在第一次 pod install 前可能還不存在；存在才改
edit("ios/Podfile", (s) => s.replace(/^#?\s*platform :ios, '[0-9.]+'/m, "platform :ios, '15.0'"));

// flutter create 產生的範例測試引用不存在的 MyApp，刪掉免得誤會
const t = path.join(root, "test/widget_test.dart");
if (fs.existsSync(t) && fs.readFileSync(t, "utf8").includes("MyApp")) { fs.rmSync(t); changed.push("test/widget_test.dart（刪除範例）"); }

console.log(changed.length ? "✔ 已套用設定：" + changed.join("、") : "✔ 設定先前就套用過了");
