Pod::Spec.new do |s|
  s.name             = 'apns_probe'
  s.version          = '0.0.1'
  s.summary          = 'Neara：記錄 iPhone 向 Apple 註冊推播的結果'
  s.homepage         = 'https://neara-care.web.app'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Neara' => 'wangzheqi95@gmail.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'apns_probe/Sources/apns_probe/**/*.swift'
  s.dependency 'Flutter'
  s.platform         = :ios, '13.0'
  s.swift_version    = '5.0'
end
