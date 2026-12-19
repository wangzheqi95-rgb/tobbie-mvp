import Flutter
import UIKit

/// 只「記錄」iPhone 向 Apple 註冊推播的結果，不改變註冊流程（註冊仍由 Firebase 推播套件負責）。
/// Flutter 會把 App 收到的系統事件轉給每個外掛，所以這裡收得到成功或失敗的通知。
public class ApnsProbePlugin: NSObject, FlutterPlugin {
  private static var callback = "none"
  private static var error: String?

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(name: "neara/apns_probe", binaryMessenger: registrar.messenger())
    let instance = ApnsProbePlugin()
    registrar.addMethodCallDelegate(instance, channel: channel)
    registrar.addApplicationDelegate(instance)
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    if call.method == "register" {
      // Flutter 新的 UIScene 啟動方式會讓 Firebase 推播套件錯過「App 開好了」的時間點，
      // 結果從來沒向 Apple 要推播編號。這裡由 App 主動要一次（已有編號時 Apple 會直接再給一次）。
      DispatchQueue.main.async { UIApplication.shared.registerForRemoteNotifications() }
      result(true)
      return
    }
    guard call.method == "status" else { result(FlutterMethodNotImplemented); return }
    var m: [String: Any] = [
      "callback": ApnsProbePlugin.callback,
      "registered": UIApplication.shared.isRegisteredForRemoteNotifications,
    ]
    if let e = ApnsProbePlugin.error { m["error"] = e }
    result(m)
  }

  public func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
    ApnsProbePlugin.callback = "ok"
  }

  public func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
    let e = error as NSError
    ApnsProbePlugin.callback = "fail"
    ApnsProbePlugin.error = "\(e.domain) \(e.code)：\(e.localizedDescription)"
  }
}
